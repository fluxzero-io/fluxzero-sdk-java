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

import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.persisting.eventsourcing.Apply;
import io.fluxzero.sdk.persisting.eventsourcing.InterceptApply;
import io.fluxzero.sdk.test.Given;
import io.fluxzero.sdk.test.TestFixture;
import io.fluxzero.sdk.test.Then;
import io.fluxzero.sdk.tracking.handling.Association;
import io.fluxzero.sdk.tracking.handling.HandleEvent;
import io.fluxzero.sdk.tracking.handling.HandleQuery;
import io.fluxzero.sdk.tracking.handling.Request;
import jakarta.annotation.Nullable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.IntFunction;
import java.util.function.Supplier;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Which Models a method gets as parameter: a rule, an interceptor, an {@code @Apply}, and the handler of a query or
 * event. A person is named by the message, its team and company are found through the person.
 * <p>
 * To cover another parameter, situation or place, add it to the enum: all combinations with it are then made.
 */
class ModelParameterMatrixTest {

    /** How the parameter is declared. */
    enum Parameter {
        PERSON(SeePerson::new, PreparePerson::new, new OnPerson()),
        NULLABLE_PERSON(SeeNullablePerson::new, PrepareNullablePerson::new, new OnNullablePerson()),
        PERSON_GRAPH(SeePersonGraph::new, PreparePersonGraph::new, new OnPersonGraph()),
        TEAM(SeeTeam::new, PrepareTeam::new, new OnTeam()),
        NULLABLE_TEAM(SeeNullableTeam::new, PrepareNullableTeam::new, new OnNullableTeam()),
        TEAM_GRAPH(SeeTeamGraph::new, PrepareTeamGraph::new, new OnTeamGraph()),
        COMPANY(SeeCompany::new, PrepareCompany::new, new OnCompany()),
        NULLABLE_COMPANY(SeeNullableCompany::new, PrepareNullableCompany::new, new OnNullableCompany()),
        COMPANY_GRAPH(SeeCompanyGraph::new, PrepareCompanyGraph::new, new OnCompanyGraph()),
        TEAM_OF_PERSON(SeeTeamOfPerson::new, PrepareTeamOfPerson::new, new OnTeamOfPerson()),
        NULLABLE_TEAM_OF_PERSON(SeeNullableTeamOfPerson::new, PrepareNullableTeamOfPerson::new, new OnNullableTeamOfPerson()),
        TEAM_GRAPH_OF_PERSON(SeeTeamGraphOfPerson::new, PrepareTeamGraphOfPerson::new, new OnTeamGraphOfPerson()),
        COMPANY_OF_PERSON(SeeCompanyOfPerson::new, PrepareCompanyOfPerson::new, new OnCompanyOfPerson()),
        NULLABLE_COMPANY_OF_PERSON(SeeNullableCompanyOfPerson::new, PrepareNullableCompanyOfPerson::new, new OnNullableCompanyOfPerson()),
        COMPANY_GRAPH_OF_PERSON(SeeCompanyGraphOfPerson::new, PrepareCompanyGraphOfPerson::new, new OnCompanyGraphOfPerson()),
        PERSON_BY_EMAIL(SeePersonByEmail::new, PreparePersonByEmail::new, new OnPersonByEmail()),
        NULLABLE_PERSON_BY_EMAIL(SeeNullablePersonByEmail::new, PrepareNullablePersonByEmail::new, new OnNullablePersonByEmail()),
        PERSON_GRAPH_BY_EMAIL(SeePersonGraphByEmail::new, PreparePersonGraphByEmail::new, new OnPersonGraphByEmail()),
        OTHER_PERSON(SeeOtherPerson::new, PrepareOtherPerson::new, new OnOtherPerson()),
        NULLABLE_OTHER_PERSON(SeeNullableOtherPerson::new, PrepareNullableOtherPerson::new, new OnNullableOtherPerson()),
        PERSON_GRAPHS(SeePersonGraphs::new, PreparePersonGraphs::new, new OnPersonGraphs());

        final Create see, prepare;
        final Object eventHandler;

        Parameter(Create see, Create prepare, Object eventHandler) {
            this.see = see;
            this.prepare = prepare;
            this.eventHandler = eventHandler;
        }

        boolean isGraph() { return name().contains("GRAPH"); }
        boolean isNullable() { return name().startsWith("NULLABLE"); }
        boolean isList() { return name().endsWith("GRAPHS"); }

        /** What this gives without Fluxzero, or null if there is no such Model. */
        String expected(Situation now) {
            if (isList()) {
                return List.of(now.person() == null ? "nothing" : now.person(), "bob=1").toString();
            }
            return name().contains("TEAM") ? now.team() : name().contains("COMPANY") ? now.company()
                    : name().contains("OTHER") ? "bob=1" : now.person();
        }
    }

    interface Create { Object create(String reportId, PersonId personId, String email, String otherId, List<String> personIds); }

    /** What happened before, and which person, team and company there are then. */
    enum Situation {
        CREATED("ann=1", "red=1", "acme=1", number -> List.of()),
        CHANGED("ann=2", "red=2", "acme=2", number -> List.of(new Raise("ann" + number, "red" + number, "acme" + number))),
        MOVED("ann=1", "blue=1", "other=1", number -> List.of(new Move("ann" + number, "blue" + number))),
        PERSON_DELETED(null, null, null, number -> List.of(new DeletePerson("ann" + number))),
        TEAM_DELETED("ann=1", null, null, number -> List.of(new DeleteTeam("red" + number))),
        COMPANY_DELETED("ann=1", "red=1", null, number -> List.of(new DeleteCompany("acme" + number)));

        final String person, team, company;
        final IntFunction<List<Object>> updates;

        Situation(String person, String team, String company, IntFunction<List<Object>> updates) {
            this.person = person;
            this.team = team;
            this.company = company;
            this.updates = updates;
        }

        String person() { return person; }
        String team() { return team; }
        String company() { return company; }
    }

    /** Where the parameter is used, and what happens there without the Model that it needs. */
    enum Place {
        RULE("not called"), INTERCEPTOR("not called"), APPLY("Not found."), QUERY("Not found."), EVENT("not called");

        final String missing;

        Place(String missing) { this.missing = missing; }
    }

    /** What the methods received, by the ID of the report. */
    static final Map<String, Object> received = new ConcurrentHashMap<>();

    static void receive(String reportId, Place place, Object value) { received.put(reportId + "-" + place, describe(value)); }

    static String describe(Object value) {
        return switch (value) {
            case null -> "null";
            case Graph<?> graph -> graph.isEmpty() ? "nothing" : describe(graph.get());
            case List<?> list -> list.stream().map(ModelParameterMatrixTest::describe).toList().toString();
            case Named named -> named.name().replaceAll("\\d+$", "") + "=" + named.value();
            default -> value.toString();
        };
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void everyMethodGetsTheModels(boolean async) {
        for (boolean inOneCommit : new boolean[]{false, true}) {
            for (Situation situation : Situation.values()) { check(async, situation, inOneCommit); }
        }
        assertEquals("", String.join("\n", differences));
    }

    final List<String> differences = new ArrayList<>();

    private void check(boolean async, Situation situation, boolean inOneCommit) {
        List<Object> handlers = new ArrayList<>(List.of(Company.class, Team.class, Person.class, Report.class));
        Stream.of(Parameter.values()).forEach(parameter -> {
            handlers.add(parameter.eventHandler);
            handlers.add(parameter.see.create(null, null, null, null, null).getClass());
        });
        Given<?> fixture = async ? TestFixture.createAsync(handlers.toArray()) : TestFixture.create(handlers.toArray());
        Map<String, String> results = new LinkedHashMap<>();
        for (Parameter parameter : Parameter.values()) {
            String id = String.join("-", "" + async, "" + inOneCommit, "" + situation, "" + parameter);
            // Each has its own Models, with the same number in their IDs.
            int number = parameter.ordinal() * 2, prepared = number + 1;
            Object see = create(parameter.see, id, number);
            fixture = fixture.whenExecuting(fc -> {
                results.put(id + "-" + Place.APPLY, attempt(() -> {
                    update(situation, inOneCommit, number, see);
                    return Fluxzero.loadModel(id, Report.class).get().text();
                }));
                attempt(() -> {
                    update(situation, inOneCommit, prepared, create(parameter.prepare, id, prepared));
                    return null;
                });
                fc.cache().clear();
                results.put(id + "-rebuilt", attempt(() -> describe(Fluxzero.loadModel(id, Report.class))));
            }).andThen();
            Then<?> asked = fixture.whenQuery(see);
            if (!inOneCommit) { results.put(id + "-" + Place.QUERY, attempt(asked::getResult)); }
            fixture = asked.expectThat(fc -> {
                String expected = parameter.expected(situation);
                // Without an ancestor there is no ID of it either, so there is no Graph to give.
                boolean ancestor = parameter.name().contains("TEAM") || parameter.name().contains("COMPANY");
                boolean absent = expected == null && !parameter.isNullable() && (!parameter.isGraph() || ancestor)
                                 || situation.person() == null && parameter.name().endsWith("OF_PERSON");
                String value = expected != null ? expected : parameter.isGraph() ? "nothing" : "null";
                for (Place place : List.of(Place.RULE, Place.INTERCEPTOR, Place.EVENT)) {
                    results.put(id + "-" + place, "" + received.getOrDefault(id + "-" + place, place.missing));
                }
                results.forEach((key, actual) -> {
                    Place place = Stream.of(Place.values()).filter(p -> key.endsWith("-" + p)).findFirst().orElse(null);
                    String wanted = place == null ? absent ? "nothing" : value : absent ? place.missing : value;
                    if (!wanted.equals(actual)) { differences.add("%s: expected %s but was %s".formatted(key, wanted, actual)); }
                });
                results.clear();
            }).andThen();
        }
    }

    private static Object create(Create type, String reportId, int number) {
        return type.create(reportId, new PersonId("ann" + number), "ann" + number + "@mail", "bob" + number,
                           List.of("ann" + number, "bob" + number));
    }

    private static void update(Situation situation, boolean inOneCommit, int number, Object last) {
        Fluxzero.assertAndApply(new Add("ann" + number, "red" + number, "acme" + number));
        Fluxzero.assertAndApply(new Add("bob" + number, "blue" + number, "other" + number));
        List<Object> updates = new ArrayList<>(situation.updates.apply(number));
        updates.add(last);
        if (inOneCommit) { Fluxzero.assertAndApply(new All(updates)); } else { updates.forEach(Fluxzero::assertAndApply); }
    }

    private static String attempt(Supplier<Object> action) {
        try {
            Object result = action.get();
            return result instanceof Throwable e ? message(e) : "" + result;
        } catch (Throwable e) {
            return message(e);
        }
    }

    private static String message(Throwable e) { return e.getMessage() == null ? e.toString() : e.getMessage(); }

    interface Named {
        String name();
        int value();
    }

    @Model record Company(@EntityId String companyId, int value) implements Named { public String name() { return companyId; } }

    @Model record Team(@EntityId String teamId, @Parent(value = Company.class, deleteOnParentDeletion = false) String companyId,
                       int value) implements Named { public String name() { return teamId; } }

    @Model record Person(@EntityId String personId, @Alias String email,
                         @Parent(value = Team.class, deleteOnParentDeletion = false) String teamId, int value) implements Named {
        public String name() { return personId; }
    }

    static class PersonId extends Id<Person> { PersonId(String id) { super(id); } }

    /** Keeps what an {@code @Apply} received. */
    @Model record Report(@EntityId String reportId, String text) {
        @Override public String toString() { return text; }
    }

    record Add(String personId, String teamId, String companyId) {
        @Apply Company company(@Nullable Company company) { return new Company(companyId, 1); }
        @Apply Team team(@Nullable Team team) { return new Team(teamId, companyId, 1); }
        @Apply Person person(@Nullable Person person) { return new Person(personId, personId + "@mail", teamId, 1); }
    }

    record Raise(String personId, String teamId, String companyId) {
        @Apply Company company(Company company) { return new Company(companyId, company.value() + 1); }
        @Apply Team team(Team team) { return new Team(teamId, team.companyId(), team.value() + 1); }
        @Apply Person person(Person person) { return new Person(personId, person.email(), person.teamId(), person.value() + 1); }
    }

    record Move(String personId, String toTeam) {
        @Apply Person person(Person person) { return new Person(personId, person.email(), toTeam, person.value()); }
    }

    record DeletePerson(String personId) { @Apply Person person(Person person) { return null; } }
    record DeleteTeam(String teamId) { @Apply Team team(Team team) { return null; } }
    record DeleteCompany(String companyId) { @Apply Company company(Company company) { return null; } }

    /** Makes all updates in one commit. */
    record All(List<Object> updates) { @InterceptApply List<Object> all() { return updates; } }

    record SeePerson(String reportId, PersonId personId, String email, String otherId, List<String> personIds) implements Request<String> {
        @AssertLegal void check(Person person) { receive(reportId, Place.RULE, person); }
        @Apply Report apply(@Nullable Report report, Person person) { return new Report(reportId, describe(person)); }
        @HandleQuery String handle(Person person) { return describe(person); }
    }
    record PreparePerson(String reportId, PersonId personId, String email, String otherId, List<String> personIds) {
        @InterceptApply Object prepare(Person person) { receive(reportId, Place.INTERCEPTOR, person); return List.of(); }
    }
    static class OnPerson { @HandleEvent void on(SeePerson event, Person person) { receive(event.reportId(), Place.EVENT, person); } }

    record SeeNullablePerson(String reportId, PersonId personId, String email, String otherId, List<String> personIds) implements Request<String> {
        @AssertLegal void check(@Nullable Person person) { receive(reportId, Place.RULE, person); }
        @Apply Report apply(@Nullable Report report, @Nullable Person person) { return new Report(reportId, describe(person)); }
        @HandleQuery String handle(@Nullable Person person) { return describe(person); }
    }
    record PrepareNullablePerson(String reportId, PersonId personId, String email, String otherId, List<String> personIds) {
        @InterceptApply Object prepare(@Nullable Person person) { receive(reportId, Place.INTERCEPTOR, person); return List.of(); }
    }
    static class OnNullablePerson { @HandleEvent void on(SeeNullablePerson event, @Nullable Person person) { receive(event.reportId(), Place.EVENT, person); } }

    record SeePersonGraph(String reportId, PersonId personId, String email, String otherId, List<String> personIds) implements Request<String> {
        @AssertLegal void check(Graph<Person> person) { receive(reportId, Place.RULE, person); }
        @Apply Report apply(@Nullable Report report, Graph<Person> person) { return new Report(reportId, describe(person)); }
        @HandleQuery String handle(Graph<Person> person) { return describe(person); }
    }
    record PreparePersonGraph(String reportId, PersonId personId, String email, String otherId, List<String> personIds) {
        @InterceptApply Object prepare(Graph<Person> person) { receive(reportId, Place.INTERCEPTOR, person); return List.of(); }
    }
    static class OnPersonGraph { @HandleEvent void on(SeePersonGraph event, Graph<Person> person) { receive(event.reportId(), Place.EVENT, person); } }

    record SeeTeam(String reportId, PersonId personId, String email, String otherId, List<String> personIds) implements Request<String> {
        @AssertLegal void check(Team team) { receive(reportId, Place.RULE, team); }
        @Apply Report apply(@Nullable Report report, Team team) { return new Report(reportId, describe(team)); }
        @HandleQuery String handle(Team team) { return describe(team); }
    }
    record PrepareTeam(String reportId, PersonId personId, String email, String otherId, List<String> personIds) {
        @InterceptApply Object prepare(Team team) { receive(reportId, Place.INTERCEPTOR, team); return List.of(); }
    }
    static class OnTeam { @HandleEvent void on(SeeTeam event, Team team) { receive(event.reportId(), Place.EVENT, team); } }

    record SeeNullableTeam(String reportId, PersonId personId, String email, String otherId, List<String> personIds) implements Request<String> {
        @AssertLegal void check(@Nullable Team team) { receive(reportId, Place.RULE, team); }
        @Apply Report apply(@Nullable Report report, @Nullable Team team) { return new Report(reportId, describe(team)); }
        @HandleQuery String handle(@Nullable Team team) { return describe(team); }
    }
    record PrepareNullableTeam(String reportId, PersonId personId, String email, String otherId, List<String> personIds) {
        @InterceptApply Object prepare(@Nullable Team team) { receive(reportId, Place.INTERCEPTOR, team); return List.of(); }
    }
    static class OnNullableTeam { @HandleEvent void on(SeeNullableTeam event, @Nullable Team team) { receive(event.reportId(), Place.EVENT, team); } }

    record SeeTeamGraph(String reportId, PersonId personId, String email, String otherId, List<String> personIds) implements Request<String> {
        @AssertLegal void check(Graph<Team> team) { receive(reportId, Place.RULE, team); }
        @Apply Report apply(@Nullable Report report, Graph<Team> team) { return new Report(reportId, describe(team)); }
        @HandleQuery String handle(Graph<Team> team) { return describe(team); }
    }
    record PrepareTeamGraph(String reportId, PersonId personId, String email, String otherId, List<String> personIds) {
        @InterceptApply Object prepare(Graph<Team> team) { receive(reportId, Place.INTERCEPTOR, team); return List.of(); }
    }
    static class OnTeamGraph { @HandleEvent void on(SeeTeamGraph event, Graph<Team> team) { receive(event.reportId(), Place.EVENT, team); } }

    record SeeCompany(String reportId, PersonId personId, String email, String otherId, List<String> personIds) implements Request<String> {
        @AssertLegal void check(Company company) { receive(reportId, Place.RULE, company); }
        @Apply Report apply(@Nullable Report report, Company company) { return new Report(reportId, describe(company)); }
        @HandleQuery String handle(Company company) { return describe(company); }
    }
    record PrepareCompany(String reportId, PersonId personId, String email, String otherId, List<String> personIds) {
        @InterceptApply Object prepare(Company company) { receive(reportId, Place.INTERCEPTOR, company); return List.of(); }
    }
    static class OnCompany { @HandleEvent void on(SeeCompany event, Company company) { receive(event.reportId(), Place.EVENT, company); } }

    record SeeNullableCompany(String reportId, PersonId personId, String email, String otherId, List<String> personIds) implements Request<String> {
        @AssertLegal void check(@Nullable Company company) { receive(reportId, Place.RULE, company); }
        @Apply Report apply(@Nullable Report report, @Nullable Company company) { return new Report(reportId, describe(company)); }
        @HandleQuery String handle(@Nullable Company company) { return describe(company); }
    }
    record PrepareNullableCompany(String reportId, PersonId personId, String email, String otherId, List<String> personIds) {
        @InterceptApply Object prepare(@Nullable Company company) { receive(reportId, Place.INTERCEPTOR, company); return List.of(); }
    }
    static class OnNullableCompany { @HandleEvent void on(SeeNullableCompany event, @Nullable Company company) { receive(event.reportId(), Place.EVENT, company); } }

    record SeeCompanyGraph(String reportId, PersonId personId, String email, String otherId, List<String> personIds) implements Request<String> {
        @AssertLegal void check(Graph<Company> company) { receive(reportId, Place.RULE, company); }
        @Apply Report apply(@Nullable Report report, Graph<Company> company) { return new Report(reportId, describe(company)); }
        @HandleQuery String handle(Graph<Company> company) { return describe(company); }
    }
    record PrepareCompanyGraph(String reportId, PersonId personId, String email, String otherId, List<String> personIds) {
        @InterceptApply Object prepare(Graph<Company> company) { receive(reportId, Place.INTERCEPTOR, company); return List.of(); }
    }
    static class OnCompanyGraph { @HandleEvent void on(SeeCompanyGraph event, Graph<Company> company) { receive(event.reportId(), Place.EVENT, company); } }

    record SeeTeamOfPerson(String reportId, PersonId personId, String email, String otherId, List<String> personIds) implements Request<String> {
        @AssertLegal void check(Person person, Team team) { receive(reportId, Place.RULE, team); }
        @Apply Report apply(@Nullable Report report, Person person, Team team) { return new Report(reportId, describe(team)); }
        @HandleQuery String handle(Person person, Team team) { return describe(team); }
    }
    record PrepareTeamOfPerson(String reportId, PersonId personId, String email, String otherId, List<String> personIds) {
        @InterceptApply Object prepare(Person person, Team team) { receive(reportId, Place.INTERCEPTOR, team); return List.of(); }
    }
    static class OnTeamOfPerson { @HandleEvent void on(SeeTeamOfPerson event, Person person, Team team) { receive(event.reportId(), Place.EVENT, team); } }

    record SeeNullableTeamOfPerson(String reportId, PersonId personId, String email, String otherId, List<String> personIds) implements Request<String> {
        @AssertLegal void check(Person person, @Nullable Team team) { receive(reportId, Place.RULE, team); }
        @Apply Report apply(@Nullable Report report, Person person, @Nullable Team team) { return new Report(reportId, describe(team)); }
        @HandleQuery String handle(Person person, @Nullable Team team) { return describe(team); }
    }
    record PrepareNullableTeamOfPerson(String reportId, PersonId personId, String email, String otherId, List<String> personIds) {
        @InterceptApply Object prepare(Person person, @Nullable Team team) { receive(reportId, Place.INTERCEPTOR, team); return List.of(); }
    }
    static class OnNullableTeamOfPerson { @HandleEvent void on(SeeNullableTeamOfPerson event, Person person, @Nullable Team team) { receive(event.reportId(), Place.EVENT, team); } }

    record SeeTeamGraphOfPerson(String reportId, PersonId personId, String email, String otherId, List<String> personIds) implements Request<String> {
        @AssertLegal void check(Person person, Graph<Team> team) { receive(reportId, Place.RULE, team); }
        @Apply Report apply(@Nullable Report report, Person person, Graph<Team> team) { return new Report(reportId, describe(team)); }
        @HandleQuery String handle(Person person, Graph<Team> team) { return describe(team); }
    }
    record PrepareTeamGraphOfPerson(String reportId, PersonId personId, String email, String otherId, List<String> personIds) {
        @InterceptApply Object prepare(Person person, Graph<Team> team) { receive(reportId, Place.INTERCEPTOR, team); return List.of(); }
    }
    static class OnTeamGraphOfPerson { @HandleEvent void on(SeeTeamGraphOfPerson event, Person person, Graph<Team> team) { receive(event.reportId(), Place.EVENT, team); } }

    record SeeCompanyOfPerson(String reportId, PersonId personId, String email, String otherId, List<String> personIds) implements Request<String> {
        @AssertLegal void check(Person person, Company company) { receive(reportId, Place.RULE, company); }
        @Apply Report apply(@Nullable Report report, Person person, Company company) { return new Report(reportId, describe(company)); }
        @HandleQuery String handle(Person person, Company company) { return describe(company); }
    }
    record PrepareCompanyOfPerson(String reportId, PersonId personId, String email, String otherId, List<String> personIds) {
        @InterceptApply Object prepare(Person person, Company company) { receive(reportId, Place.INTERCEPTOR, company); return List.of(); }
    }
    static class OnCompanyOfPerson { @HandleEvent void on(SeeCompanyOfPerson event, Person person, Company company) { receive(event.reportId(), Place.EVENT, company); } }

    record SeeNullableCompanyOfPerson(String reportId, PersonId personId, String email, String otherId, List<String> personIds) implements Request<String> {
        @AssertLegal void check(Person person, @Nullable Company company) { receive(reportId, Place.RULE, company); }
        @Apply Report apply(@Nullable Report report, Person person, @Nullable Company company) { return new Report(reportId, describe(company)); }
        @HandleQuery String handle(Person person, @Nullable Company company) { return describe(company); }
    }
    record PrepareNullableCompanyOfPerson(String reportId, PersonId personId, String email, String otherId, List<String> personIds) {
        @InterceptApply Object prepare(Person person, @Nullable Company company) { receive(reportId, Place.INTERCEPTOR, company); return List.of(); }
    }
    static class OnNullableCompanyOfPerson { @HandleEvent void on(SeeNullableCompanyOfPerson event, Person person, @Nullable Company company) { receive(event.reportId(), Place.EVENT, company); } }

    record SeeCompanyGraphOfPerson(String reportId, PersonId personId, String email, String otherId, List<String> personIds) implements Request<String> {
        @AssertLegal void check(Person person, Graph<Company> company) { receive(reportId, Place.RULE, company); }
        @Apply Report apply(@Nullable Report report, Person person, Graph<Company> company) { return new Report(reportId, describe(company)); }
        @HandleQuery String handle(Person person, Graph<Company> company) { return describe(company); }
    }
    record PrepareCompanyGraphOfPerson(String reportId, PersonId personId, String email, String otherId, List<String> personIds) {
        @InterceptApply Object prepare(Person person, Graph<Company> company) { receive(reportId, Place.INTERCEPTOR, company); return List.of(); }
    }
    static class OnCompanyGraphOfPerson { @HandleEvent void on(SeeCompanyGraphOfPerson event, Person person, Graph<Company> company) { receive(event.reportId(), Place.EVENT, company); } }

    record SeePersonByEmail(String reportId, PersonId personId, String email, String otherId, List<String> personIds) implements Request<String> {
        @AssertLegal void check(@Association("email") Person person) { receive(reportId, Place.RULE, person); }
        @Apply Report apply(@Nullable Report report, @Association("email") Person person) { return new Report(reportId, describe(person)); }
        @HandleQuery String handle(@Association("email") Person person) { return describe(person); }
    }
    record PreparePersonByEmail(String reportId, PersonId personId, String email, String otherId, List<String> personIds) {
        @InterceptApply Object prepare(@Association("email") Person person) { receive(reportId, Place.INTERCEPTOR, person); return List.of(); }
    }
    static class OnPersonByEmail { @HandleEvent void on(SeePersonByEmail event, @Association("email") Person person) { receive(event.reportId(), Place.EVENT, person); } }

    record SeeNullablePersonByEmail(String reportId, PersonId personId, String email, String otherId, List<String> personIds) implements Request<String> {
        @AssertLegal void check(@Association("email") @Nullable Person person) { receive(reportId, Place.RULE, person); }
        @Apply Report apply(@Nullable Report report, @Association("email") @Nullable Person person) { return new Report(reportId, describe(person)); }
        @HandleQuery String handle(@Association("email") @Nullable Person person) { return describe(person); }
    }
    record PrepareNullablePersonByEmail(String reportId, PersonId personId, String email, String otherId, List<String> personIds) {
        @InterceptApply Object prepare(@Association("email") @Nullable Person person) { receive(reportId, Place.INTERCEPTOR, person); return List.of(); }
    }
    static class OnNullablePersonByEmail { @HandleEvent void on(SeeNullablePersonByEmail event, @Association("email") @Nullable Person person) { receive(event.reportId(), Place.EVENT, person); } }

    record SeePersonGraphByEmail(String reportId, PersonId personId, String email, String otherId, List<String> personIds) implements Request<String> {
        @AssertLegal void check(@Association("email") Graph<Person> person) { receive(reportId, Place.RULE, person); }
        @Apply Report apply(@Nullable Report report, @Association("email") Graph<Person> person) { return new Report(reportId, describe(person)); }
        @HandleQuery String handle(@Association("email") Graph<Person> person) { return describe(person); }
    }
    record PreparePersonGraphByEmail(String reportId, PersonId personId, String email, String otherId, List<String> personIds) {
        @InterceptApply Object prepare(@Association("email") Graph<Person> person) { receive(reportId, Place.INTERCEPTOR, person); return List.of(); }
    }
    static class OnPersonGraphByEmail { @HandleEvent void on(SeePersonGraphByEmail event, @Association("email") Graph<Person> person) { receive(event.reportId(), Place.EVENT, person); } }

    record SeeOtherPerson(String reportId, PersonId personId, String email, String otherId, List<String> personIds) implements Request<String> {
        @AssertLegal void check(@Association("otherId") Person other) { receive(reportId, Place.RULE, other); }
        @Apply Report apply(@Nullable Report report, @Association("otherId") Person other) { return new Report(reportId, describe(other)); }
        @HandleQuery String handle(@Association("otherId") Person other) { return describe(other); }
    }
    record PrepareOtherPerson(String reportId, PersonId personId, String email, String otherId, List<String> personIds) {
        @InterceptApply Object prepare(@Association("otherId") Person other) { receive(reportId, Place.INTERCEPTOR, other); return List.of(); }
    }
    static class OnOtherPerson { @HandleEvent void on(SeeOtherPerson event, @Association("otherId") Person other) { receive(event.reportId(), Place.EVENT, other); } }

    record SeeNullableOtherPerson(String reportId, PersonId personId, String email, String otherId, List<String> personIds) implements Request<String> {
        @AssertLegal void check(@Association("otherId") @Nullable Person other) { receive(reportId, Place.RULE, other); }
        @Apply Report apply(@Nullable Report report, @Association("otherId") @Nullable Person other) { return new Report(reportId, describe(other)); }
        @HandleQuery String handle(@Association("otherId") @Nullable Person other) { return describe(other); }
    }
    record PrepareNullableOtherPerson(String reportId, PersonId personId, String email, String otherId, List<String> personIds) {
        @InterceptApply Object prepare(@Association("otherId") @Nullable Person other) { receive(reportId, Place.INTERCEPTOR, other); return List.of(); }
    }
    static class OnNullableOtherPerson { @HandleEvent void on(SeeNullableOtherPerson event, @Association("otherId") @Nullable Person other) { receive(event.reportId(), Place.EVENT, other); } }

    record SeePersonGraphs(String reportId, PersonId personId, String email, String otherId, List<String> personIds) implements Request<String> {
        @AssertLegal void check(@Association("personIds") List<Graph<Person>> persons) { receive(reportId, Place.RULE, persons); }
        @Apply Report apply(@Nullable Report report, @Association("personIds") List<Graph<Person>> persons) { return new Report(reportId, describe(persons)); }
        @HandleQuery String handle(@Association("personIds") List<Graph<Person>> persons) { return describe(persons); }
    }
    record PreparePersonGraphs(String reportId, PersonId personId, String email, String otherId, List<String> personIds) {
        @InterceptApply Object prepare(@Association("personIds") List<Graph<Person>> persons) { receive(reportId, Place.INTERCEPTOR, persons); return List.of(); }
    }
    static class OnPersonGraphs { @HandleEvent void on(SeePersonGraphs event, @Association("personIds") List<Graph<Person>> persons) { receive(event.reportId(), Place.EVENT, persons); } }
}
