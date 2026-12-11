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
import io.fluxzero.sdk.tracking.handling.HandleMetrics;
import io.fluxzero.sdk.tracking.handling.Request;
import io.fluxzero.sdk.web.WebRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A Model's {@code @Apply} method may not publish messages, live or while the Model is rebuilt; legacy aggregates may.
 */
class ModelApplyPublicationTest {
    private static final List<String> METRICS = new CopyOnWriteArrayList<>();
    private static final List<String> OBSERVED = new CopyOnWriteArrayList<>();
    private static volatile Publication rebuildPublication;

    @AfterEach
    void reset() {
        rebuildPublication = null;
        METRICS.clear();
        OBSERVED.clear();
    }

    static Stream<Arguments> publications() {
        return Arrays.stream(Publication.values())
                .flatMap(p -> Stream.of(Arguments.of(p, false), Arguments.of(p, true)));
    }

    @ParameterizedTest
    @MethodSource("publications")
    void aLiveApplyThatPublishesFailsAndStoresNothing(Publication publication, boolean async) {
        // An asynchronous handler reports a technical failure without its details.
        fixture(async)
                .whenCommand(new Create("c", publication))
                .expectExceptionalResult((Throwable e) -> async || rejection(e, Create.class.getName() + ".apply(..)"))
                .expectNoEvents()
                .expectThat(fc -> assertTrue(Fluxzero.loadModel("c", Counter.class).isEmpty()));
    }

    @ParameterizedTest
    @MethodSource("publications")
    void rebuildingAModelWhoseApplyPublishesFails(Publication publication, boolean async) {
        fixture(async)
                .givenCommands(new Create("c", null), new Increment("c"))
                .whenExecuting(fc -> {
                    rebuildPublication = publication;
                    Exception error = assertThrows(Exception.class,
                            () -> Fluxzero.loadModel("c", Counter.class).get());
                    assertTrue(rejection(error, Increment.class.getName() + ".apply(..)"), error.toString());
                })
                .expectNoMetrics();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aMemberApplyThatPublishesFails(boolean async) {
        fixture(async)
                .givenCommands(new CreateOwner("o"))
                .whenExecuting(fc -> {
                    Exception error = assertThrows(Exception.class,
                            () -> Fluxzero.loadGraph("o", Owner.class).assertAndApply(new RenamePart("p", "new")));
                    assertTrue(rejection(error, Part.class.getName() + ".rename(..)"), error.toString());
                })
                .expectThat(fc -> assertEquals("old", Fluxzero.loadModel("o", Owner.class).get().part().name()));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void anApplyWithoutPublicationsAndReadsStillWorks(boolean async) {
        fixture(async)
                .givenCommands(new Create("other", null))
                .whenCommand(new CreateReading("c", "other"))
                .expectEvents(CreateReading.class)
                .expectThat(fc -> assertEquals(1, Fluxzero.loadModel("c", Counter.class).get().count()));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void anAggregateApplyMayStillPublish(boolean async) {
        fixture(async)
                .whenCommand(new CreateLegacy("l"))
                .expectMetrics(new Applied("legacy"))
                .expectThat(fc -> assertEquals(List.of("legacy"), METRICS))
                .expectThat(fc -> assertEquals(List.of("legacy aggregate"), OBSERVED));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void anAggregateUpdateInsideAModelApplyFails(boolean async) {
        fixture(async)
                .whenCommand(new CreateViaAggregate("c"))
                .expectExceptionalResult(
                        (Throwable e) -> async || rejection(e, CreateViaAggregate.class.getName() + ".apply(..)"))
                .expectNoEvents()
                .expectThat(fc -> assertTrue(Fluxzero.loadModel("c", Counter.class).isEmpty()));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void graphReportsApplyingAndLoading(boolean async) {
        fixture(async)
                .givenCommands(new CreateProbe("p"), new UpdateProbe("p"))
                .whenExecuting(fc -> {
                    assertEquals(List.of("create applying", "update applying"), OBSERVED);
                    assertFalse(Graph.isApplying());
                    assertFalse(Graph.isLoading());
                    OBSERVED.clear();
                    Fluxzero.loadModel("p", Probe.class).get();
                    assertEquals(List.of("create applying loading", "update applying loading"), OBSERVED);
                    assertFalse(Graph.isApplying());
                    assertFalse(Graph.isLoading());
                });
    }

    private static String observe(String step) {
        return step + (Graph.isApplying() ? " applying" : "") + (Graph.isLoading() ? " loading" : "")
               + (Entity.isApplying() && !Graph.isApplying() ? " aggregate" : "");
    }

    private static boolean rejection(Throwable error, String applyMethod) {
        for (Throwable e = error; e != null; e = e.getCause()) {
            if (e instanceof IllegalStateException && e.getMessage() != null
                && e.getMessage().contains("FZ-SDK-0011") && e.getMessage().contains(applyMethod)) {
                return true;
            }
        }
        return false;
    }

    private static TestFixture fixture(boolean async) {
        Object[] handlers = {new LegacyHandler(), new MetricsSink()};
        return async ? TestFixture.createAsync(handlers) : TestFixture.create(handlers);
    }

    enum Publication {
        EVENT, COMMAND, COMMAND_AND_WAIT, QUERY, QUERY_AND_WAIT, CUSTOM, METRICS, WEB_REQUEST, SCHEDULE,
        SCHEDULED_COMMAND;

        void publish() {
            switch (this) {
                case EVENT -> Fluxzero.publishEvent(new Applied("event"));
                case COMMAND -> Fluxzero.sendAndForgetCommand(new Applied("command"));
                case COMMAND_AND_WAIT -> Fluxzero.sendCommandAndWait(new Applied("command"));
                case QUERY -> Fluxzero.query(new Lookup());
                case QUERY_AND_WAIT -> Fluxzero.queryAndWait(new Lookup());
                case CUSTOM -> Fluxzero.get().customGateway("audit").sendAndForget(new Applied("custom"));
                case METRICS -> Fluxzero.publishMetrics(new Applied("metrics"));
                case WEB_REQUEST -> Fluxzero.get().webRequestGateway().sendAndForget(io.fluxzero.common.Guarantee.NONE,
                        WebRequest.get("https://example.com/").build());
                case SCHEDULE -> Fluxzero.schedule(new Applied("schedule"), Duration.ofMinutes(1));
                case SCHEDULED_COMMAND -> Fluxzero.scheduleCommand(new Applied("command"), Duration.ofMinutes(1));
            }
        }
    }

    record Applied(String what) {
    }

    record Lookup() implements Request<String> {
    }

    @Model(searchable = false, cached = false)
    record Counter(@EntityId String id, int count) {
    }

    record Create(String id, Publication publication) {
        @Apply
        Counter apply() {
            if (publication != null) {
                publication.publish();
            }
            return new Counter(id, 0);
        }
    }

    record Increment(String id) {
        @Apply
        Counter apply(Counter counter) {
            if (rebuildPublication != null) {
                rebuildPublication.publish();
            }
            return new Counter(counter.id(), counter.count() + 1);
        }
    }

    record CreateViaAggregate(String id) {
        @Apply
        Counter apply() {
            Fluxzero.loadAggregate("legacy-" + id, Legacy.class).apply(new LegacyCreated("legacy-" + id));
            return new Counter(id, 0);
        }
    }

    @Model(searchable = false, cached = false)
    record Probe(@EntityId String id) {
    }

    record CreateProbe(String id) {
        @Apply
        Probe apply() {
            OBSERVED.add(observe("create"));
            return new Probe(id);
        }
    }

    record UpdateProbe(String id) {
        @Apply
        Probe apply(Probe probe) {
            OBSERVED.add(observe("update"));
            return probe;
        }
    }

    record CreateReading(String id, String otherId) {
        @Apply
        Counter apply() {
            int other = Fluxzero.loadModel(otherId, Counter.class).get().count();
            return new Counter(id, other + 1);
        }
    }

    @Model(searchable = false)
    record Owner(@EntityId String id, @Member Part part) {
    }

    record Part(@EntityId String partId, String name) {
        @Apply
        Part rename(RenamePart event) {
            Fluxzero.publishMetrics(new Applied("member"));
            return new Part(partId, event.name());
        }
    }

    record CreateOwner(String id) {
        @Apply
        Owner apply() {
            return new Owner(id, new Part("p", "old"));
        }
    }

    record RenamePart(String partId, String name) {
    }

    @Aggregate
    record Legacy(String id) {
        @Apply
        static Legacy create(LegacyCreated event) {
            Fluxzero.publishMetrics(new Applied("legacy"));
            OBSERVED.add(observe("legacy"));
            return new Legacy(event.id());
        }
    }

    record CreateLegacy(String id) {
    }

    record LegacyCreated(String id) {
    }

    static class LegacyHandler {
        @io.fluxzero.sdk.tracking.handling.HandleCommand
        void handle(CreateLegacy command) {
            Fluxzero.loadAggregate(command.id(), Legacy.class).apply(new LegacyCreated(command.id()));
        }
    }

    static class MetricsSink {
        @HandleMetrics
        void handle(Applied applied) {
            METRICS.add(applied.what());
        }
    }
}
