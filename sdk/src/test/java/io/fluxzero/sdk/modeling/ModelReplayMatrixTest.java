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

import com.fasterxml.jackson.annotation.JsonTypeInfo;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.configuration.DefaultFluxzero;
import io.fluxzero.sdk.configuration.client.LocalClient;
import io.fluxzero.sdk.persisting.eventsourcing.Apply;
import io.fluxzero.sdk.persisting.eventsourcing.InterceptApply;
import io.fluxzero.sdk.test.TestFixture;
import jakarta.annotation.Nullable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiFunction;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A Model that is rebuilt from its events has the value that it had, whatever an {@link Apply @Apply} read to compute it
 * and however that changed since. This also goes for events that were stored without their outcome, by an older Runtime.
 * <p>
 * To cover another way to read or another change, add it to the enum: all combinations with it are then made.
 */
class ModelReplayMatrixTest {

    /** What an update of a person adds to the number of that person, next to 1, and how it finds that. */
    enum Read {
        BY_ID(AddById::new, What.TEAM),
        BY_ID_AS_GRAPH_LATER(AddByIdAsGraphLater::new, What.TEAM),
        TOGETHER(AddTogether::new, What.BOTH_TEAMS),
        BY_ALIAS(AddByAlias::new, What.ALIAS),
        PARAMETER(AddParameter::new, What.TEAM),
        GRAPH_PARAMETER(AddGraphParameter::new, What.TEAM),
        CHILDREN_OF_PARAMETER(AddChildrenOfParameter::new, What.CHILDREN),
        CHILDREN_OF_LOADED(AddChildrenOfLoaded::new, What.CHILDREN),
        COMPANY_OF_LOADED(AddCompanyOfLoaded::new, What.COMPANY_OF_TEAM),
        PARENT_PARAMETER((personId, teamId) -> new AddParentParameter(personId), What.OWN_TEAM),
        GRANDPARENT_PARAMETER((personId, teamId) -> new AddGrandparentParameter(personId), What.OWN_COMPANY),
        PARENT_OF_GRAPH((personId, teamId) -> new AddParentOfGraph(personId), What.OWN_TEAM),
        GRANDPARENT_OF_GRAPH((personId, teamId) -> new AddGrandparentOfGraph(personId), What.OWN_COMPANY),
        SIBLINGS_OF_GRAPH((personId, teamId) -> new AddSiblingsOfGraph(personId), What.OWN_SIBLINGS),
        PREVIOUS_OF_GRAPH((personId, teamId) -> new AddPreviousOfGraph(personId), What.PREVIOUS);

        final BiFunction<String, String, Object> update;
        final What what;

        Read(BiFunction<String, String, Object> update, What what) {
            this.update = update;
            this.what = what;
        }
    }

    enum What { TEAM, BOTH_TEAMS, ALIAS, CHILDREN, COMPANY_OF_TEAM, OWN_TEAM, OWN_COMPANY, OWN_SIBLINGS, PREVIOUS }

    /** What changes between the updates of the person. The oracle is changed in the same way. */
    enum Meanwhile {
        NOTHING {
            @Override List<Object> updates(World world) { return List.of(); }
        },
        CHANGE_READ_MODELS {
            @Override List<Object> updates(World world) {
                return List.of(world.put(world.team().plus(100)), world.put(world.second().plus(200)), world.put(world.company().plus(1000)),
                               world.put(world.colleague().plus(9999)));
            }
        },
        MOVE_ALIAS {
            @Override List<Object> updates(World world) {
                Team team = world.team(), second = world.second();
                return List.of(world.put(new Team(team.teamId(), team.companyId(), null, team.number())),
                               world.put(new Team(second.teamId(), second.companyId(), world.id + "-team-code", second.number())));
            }
        },
        MOVE_PERSON {
            @Override List<Object> updates(World world) {
                return List.of(world.put(new Person(world.person().personId(), world.id + "-team-second", world.person().number())));
            }
        },
        MOVE_COLLEAGUE {
            @Override List<Object> updates(World world) {
                return List.of(world.put(new Person(world.colleague().personId(), world.id + "-team-second", world.colleague().number())));
            }
        },
        MOVE_TEAM {
            @Override List<Object> updates(World world) {
                Team team = world.team();
                return List.of(world.put(new Team(team.teamId(), world.id + "-company-second", team.code(), team.number())));
            }
        },
        DELETE_TEAM {
            @Override List<Object> updates(World world) {
                world.teams.remove(world.id + "-team");
                return List.of(new DeleteTeam(world.id + "-team"));
            }
        },
        DELETE_COMPANY {
            @Override List<Object> updates(World world) {
                world.companies.remove(world.id + "-company");
                return List.of(new DeleteCompany(world.id + "-company"));
            }
        };

        abstract List<Object> updates(World world);
    }

    /** What all Models must be, computed without Fluxzero. */
    static final class World {
        final String id;
        final Map<String, Company> companies = new LinkedHashMap<>();
        final Map<String, Team> teams = new LinkedHashMap<>();
        final Map<String, Person> persons = new LinkedHashMap<>();
        final List<Integer> numbers = new ArrayList<>();

        World(String id) { this.id = id; }

        List<Object> create() {
            return List.of(put(new Company(id + "-company", 1000)), put(new Company(id + "-company-second", 2000)),
                           put(new Team(id + "-team", id + "-company", id + "-team-code", 10)),
                           put(new Team(id + "-team-second", id + "-company-second", null, 20)),
                           put(new Person(id + "-colleague", id + "-team", 3)), put(new Person(id + "-person", id + "-team", 1)));
        }

        Object put(Company company) { companies.put(company.companyId(), company); return new PutCompany(company.companyId(), company.number()); }
        Object put(Team team) { teams.put(team.teamId(), team); return new PutTeam(team.teamId(), team.companyId(), team.code(), team.number()); }
        Object put(Person person) {
            if (person.personId().endsWith("-person")) { numbers.add(person.number()); }
            persons.put(person.personId(), person);
            return new PutPerson(person.personId(), person.teamId(), person.number());
        }

        Company company() { return companies.get(id + "-company"); }
        Team team() { return teams.get(id + "-team"); }
        Team second() { return teams.get(id + "-team-second"); }
        Person person() { return persons.get(id + "-person"); }
        Person colleague() { return persons.get(id + "-colleague"); }

        int read(What what) {
            Team own = teams.get(person().teamId());
            return switch (what) {
                case TEAM -> number(team());
                case BOTH_TEAMS -> number(team()) + number(second());
                case ALIAS -> number(teams.values().stream().filter(team -> team.code() != null).findFirst().orElse(null));
                case CHILDREN -> children(team());
                case COMPANY_OF_TEAM -> company(team());
                case OWN_TEAM -> number(own);
                case OWN_COMPANY -> company(own);
                case OWN_SIBLINGS -> children(own);
                case PREVIOUS -> numbers.size() < 2 ? 0 : numbers.get(numbers.size() - 2);
            };
        }

        private int company(Team team) { return team == null ? 0 : number(companies.get(team.companyId())); }

        private int children(Team team) {
            return team == null ? 0 : persons.values().stream().filter(person -> team.teamId().equals(person.teamId())).mapToInt(Person::number).sum();
        }
    }

    static Stream<Arguments> settings() {
        return Stream.of(false, true).flatMap(older -> Stream.of(false, true).map(async -> Arguments.of(older, async)));
    }

    @ParameterizedTest(name = "older Runtime={0}, async={1}")
    @MethodSource("settings")
    void everyModelIsRebuiltWithTheValueThatItHad(boolean olderRuntime, boolean async) {
        var client = olderRuntime ? new WithoutOutcomesClient() : LocalClient.newInstance(null);
        Object[] types = {Company.class, Team.class, Person.class};
        var fixture = async ? TestFixture.createAsync(DefaultFluxzero.builder(), client, types)
                : TestFixture.create(DefaultFluxzero.builder(), client, types);
        List<World> worlds = new ArrayList<>();
        List<String> differences = new ArrayList<>();
        fixture.whenExecuting(fc -> {
            for (Read read : Read.values()) {
                for (Meanwhile meanwhile : Meanwhile.values()) {
                    World world = new World(read + "-" + meanwhile);
                    worlds.add(world);
                    Fluxzero.assertAndApply(new All(world.create()));
                    add(world, read, differences);
                    meanwhile.updates(world).forEach(Fluxzero::assertAndApply);
                    add(world, read, differences);
                }
            }
            worlds.forEach(world -> compare("cached", world, differences));
            fc.cache().clear();
            worlds.forEach(world -> compare("rebuilt", world, differences));
        }).expectNoErrors();
        assertEquals("", String.join("\n", differences));
    }

    private static void add(World world, Read read, List<String> differences) {
        Person person = world.person();
        world.put(new Person(person.personId(), person.teamId(), person.number() + 1 + world.read(read.what)));
        try {
            Fluxzero.assertAndApply(read.update.apply(person.personId(), world.id + "-team"));
        } catch (Throwable e) {
            differences.add(world.id + " update: " + e.toString().lines().findFirst().orElse(""));
        }
    }

    private static void compare(String moment, World world, List<String> differences) {
        Object actual;
        try {
            actual = Fluxzero.loadModel(world.id + "-person", Person.class).revisions().map(Graph::get).map(Person::number).toList().reversed();
        } catch (Throwable e) {
            actual = e.toString().lines().findFirst().orElse("");
        }
        if (!world.numbers.equals(actual)) { differences.add("%s %s: expected %s but was %s".formatted(world.id, moment, world.numbers, actual)); }
    }

    private static int number(Numbered model) { return model == null ? 0 : model.number(); }

    interface Numbered { int number(); }

    record All(@JsonTypeInfo(use = JsonTypeInfo.Id.CLASS) List<Object> updates) { @InterceptApply List<Object> all() { return updates; } }

    @Model record Company(@EntityId String companyId, int number) implements Numbered {
        Company plus(int added) { return new Company(companyId, number + added); }
    }
    record PutCompany(String companyId, int number) { @Apply Company apply(@Nullable Company company) { return new Company(companyId, number); } }
    record DeleteCompany(String companyId) { @Apply Company apply(Company company) { return null; } }

    @Model record Team(@EntityId String teamId, @Parent(value = Company.class, deleteOnParentDeletion = false) String companyId,
                       @Alias String code, int number) implements Numbered {
        Team plus(int added) { return new Team(teamId, companyId, code, number + added); }
    }
    record PutTeam(String teamId, String companyId, String code, int number) {
        @Apply Team apply(@Nullable Team team) { return new Team(teamId, companyId, code, number); }
    }
    record DeleteTeam(String teamId) { @Apply Team apply(Team team) { return null; } }

    @Model record Person(@EntityId String personId, @Parent(value = Team.class, deleteOnParentDeletion = false) String teamId, int number) implements Numbered {
        Person plus(int added) { return new Person(personId, teamId, number + 1 + added); }
    }
    record PutPerson(String personId, String teamId, int number) {
        @Apply Person apply(@Nullable Person person) { return new Person(personId, teamId, number); }
    }

    record AddById(String personId, String teamId) {
        @Apply Person apply(Person person) { return person.plus(number(Fluxzero.loadModel(teamId, Team.class).get())); }
    }

    record AddByIdAsGraphLater(String personId, String teamId) {
        @Apply Person apply(Person person) { return person.plus(Fluxzero.loadModel(teamId, Team.class).mapIfPresent(team -> team.get().number()).orElse(0)); }
    }

    record AddTogether(String personId, String teamId) {
        @Apply Person apply(Person person) { return person.plus(Fluxzero.loadModels(List.of(teamId, teamId + "-second"), Team.class).stream().mapToInt(team -> number(team.get())).sum()); }
    }

    record AddByAlias(String personId, String teamId) {
        @Apply Person apply(Person person) { return person.plus(number(Fluxzero.loadModel(teamId + "-code", Team.class).get())); }
    }

    record AddParameter(String personId, String teamId) {
        @Apply Person apply(Person person, @Nullable Team team) { return person.plus(number(team)); }
    }

    record AddGraphParameter(String personId, String teamId) {
        @Apply Person apply(Person person, Graph<Team> team) { return person.plus(number(team.get())); }
    }

    record AddChildrenOfParameter(String personId, String teamId) {
        @Apply Person apply(Person person, Graph<Team> team) { return person.plus(team.childModels(Person.class).stream().mapToInt(Person::number).sum()); }
    }

    record AddChildrenOfLoaded(String personId, String teamId) {
        @Apply Person apply(Person person) { return person.plus(Fluxzero.loadModel(teamId, Team.class).childModels(Person.class).stream().mapToInt(Person::number).sum()); }
    }

    record AddCompanyOfLoaded(String personId, String teamId) {
        @Apply Person apply(Person person) { return person.plus(number(Fluxzero.loadModel(teamId, Team.class).ancestorModel(Company.class).orElse(null))); }
    }

    record AddParentParameter(String personId) {
        @Apply Person apply(Person person, @Nullable Team team) { return person.plus(number(team)); }
    }

    record AddGrandparentParameter(String personId) {
        @Apply Person apply(Person person, @Nullable Company company) { return person.plus(number(company)); }
    }

    record AddParentOfGraph(String personId) {
        @Apply Person apply(Graph<Person> graph) { return graph.get().plus(number(graph.parentModel(Team.class).orElse(null))); }
    }

    record AddGrandparentOfGraph(String personId) {
        @Apply Person apply(Graph<Person> graph) { return graph.get().plus(number(graph.ancestorModel(Company.class).orElse(null))); }
    }

    record AddSiblingsOfGraph(String personId) {
        @Apply Person apply(Graph<Person> graph) { return graph.get().plus(graph.parent(Team.class).stream().flatMap(team -> team.childModels(Person.class).stream()).mapToInt(Person::number).sum()); }
    }

    record AddPreviousOfGraph(String personId) {
        @Apply Person apply(Graph<Person> graph) { return graph.get().plus(graph.previous() == null ? 0 : number(graph.previous().get())); }
    }
}
