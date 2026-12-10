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
import io.fluxzero.sdk.test.TestFixture;
import io.fluxzero.sdk.tracking.TrackSelf;
import io.fluxzero.sdk.tracking.handling.HandleCommand;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A registered Model whose method names a supertype of the payload tracks that payload once, in synchronous and
 * asynchronous fixtures alike.
 */
class ModelSupertypePayloadTrackingTest {
    static final List<String> calls = new CopyOnWriteArrayList<>();
    TestFixture fixture;

    TestFixture fixture(boolean async, Object... handlers) {
        fixture = async ? TestFixture.createAsync(handlers) : TestFixture.create(handlers);
        fixture.givenCommands(new Open("c"));
        calls.clear();
        return fixture;
    }

    @AfterEach void close() { if (fixture != null) { fixture.getFluxzero().close(); } }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void subtypePayloadOfARegisteredModelIsHandledOnce(boolean async) {
        fixture(async, Counter.class).whenCommand(new Bump("c")).expectSuccessfulResult().expectNoErrors();
        assertEquals(List.of("payload:0", "model:1"), calls);
        assertEquals(11, Fluxzero.loadGraph("c", Counter.class).get().value());
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void subtypePayloadIsHandledOnceWhenFirstUsedInTheGiven(boolean async) {
        fixture(async, Counter.class).givenCommands(new Bump("c")).whenCommand(new Bump("c"))
                .expectSuccessfulResult().expectNoErrors();
        assertEquals(22, Fluxzero.loadGraph("c", Counter.class).get().value());
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void unregisteredModelStillHandlesTheSubtypePayload(boolean async) {
        fixture(async).whenCommand(new Bump("c")).expectSuccessfulResult().expectNoErrors();
        assertEquals(List.of("payload:0", "model:1"), calls);
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void selfTrackingSubtypeKeepsItsOwnHandler(boolean async) {
        // Such a payload is still registered itself, so that its own handler is installed.
        fixture(async, Counter.class).whenCommand(new Reset("c")).expectNoErrors();
        assertEquals(1, calls.stream().filter("self"::equals).count());
    }

    interface CounterCommand { String counterId(); }
    @Model(searchable = false)
    record Counter(@EntityId String counterId, int value) {
        @Apply Counter on(CounterCommand command) {
            calls.add("model:" + value);
            return new Counter(counterId, value + 10);
        }
    }
    record Open(String counterId) { @Apply Counter apply() { return new Counter(counterId, 0); } }
    record Bump(String counterId) implements CounterCommand {
        @Apply Counter apply(Counter counter) {
            calls.add("payload:" + counter.value());
            return new Counter(counterId, counter.value() + 1);
        }
    }
    @TrackSelf
    record Reset(String counterId) implements CounterCommand {
        @HandleCommand String handle() {
            calls.add("self");
            return "reset";
        }
    }
}
