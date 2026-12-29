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

import org.junit.jupiter.params.provider.CsvSource;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.common.Message;
import io.fluxzero.sdk.configuration.DefaultFluxzero;
import io.fluxzero.common.application.SimplePropertySource;
import io.fluxzero.sdk.persisting.eventsourcing.Apply;
import io.fluxzero.sdk.persisting.eventsourcing.InterceptApply;
import io.fluxzero.sdk.persisting.eventsourcing.AssertCurrent;
import io.fluxzero.sdk.test.TestFixture;
import io.fluxzero.sdk.tracking.handling.IllegalCommandException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import static org.junit.jupiter.api.Assertions.assertEquals;

class ModelAssertCurrentTest {
    static final List<String> calls = new CopyOnWriteArrayList<>();
    static final IllegalCommandException REJECTED = new IllegalCommandException("Rejected");
    TestFixture fixture;
    TestFixture fixture(boolean async) { return fixture(async, Map.of()); }
    TestFixture fixture(boolean async, Map<String,String> properties) {
        calls.clear();
        var builder = DefaultFluxzero.builder().replacePropertySource(ignored -> new SimplePropertySource(properties));
        fixture = async ? TestFixture.createAsync(builder) : TestFixture.create(builder);
        return fixture.givenCommands(new Seed("state"));
    }
    @AfterEach void close() { if (fixture != null) fixture.getFluxzero().close(); }
    static Object run(Object command) { return Fluxzero.loadAggregate("state", State.class).assertAndApply(command); }

    @ParameterizedTest @ValueSource(booleans={false,true})
    void sameTypeReplacementHasItsOwnAssertions(boolean async) {
        fixture(async).whenCommand(new Retained("state", true)).expectSuccessfulResult();
        assertEquals(List.of("retained:true:0", "retain", "retained:false:0", "retained-after:false:1", "retained-after:true:1"), calls);
    }

    static final java.util.concurrent.atomic.AtomicReference<Runnable> race=new java.util.concurrent.atomic.AtomicReference<>();
    @ParameterizedTest @ValueSource(booleans={false,true})
    void currentReadsCannotBeDiscardedByAccept(boolean async) {
        fixture(async).givenCommands(new SeedGate("gate"));
        race.set(()->java.util.concurrent.CompletableFuture.runAsync(()->fixture.getFluxzero().apply(fc->{
            Fluxzero.assertAndApply(new CloseGate("gate"));return null;
        })).join());
        fixture.whenExecuting(fc->Fluxzero.assertAndApply(new Guarded("state","gate",false)))
                .expectExceptionalResult(ModelCommitConflictException.class);
        assertEquals(0,fixture.getFluxzero().modelRepository().load("state",State.class).get().count());
    }
    @ParameterizedTest @ValueSource(booleans={false,true})
    void retryRechecksCurrentInput(boolean async) {
        fixture(async).givenCommands(new SeedGate("gate"));
        race.set(()->java.util.concurrent.CompletableFuture.runAsync(()->fixture.getFluxzero().apply(fc->{
            Fluxzero.assertAndApply(new CloseGate("gate"));return null;
        })).join());
        fixture.whenExecuting(fc->Fluxzero.assertAndApply(new Guarded("state","gate",true)))
                .expectExceptionalResult(REJECTED);
        assertEquals(0,fixture.getFluxzero().modelRepository().load("state",State.class).get().count());
    }
    @Model(searchable=false,cached=false,conflictPolicy=io.fluxzero.common.api.modeling.ModelConflictPolicy.ACCEPT) record Gate(@EntityId String gateId, boolean closed) {}
    record SeedGate(String gateId) { @Apply Gate apply(){return new Gate(gateId,false);} }
    record CloseGate(String gateId) { @Apply Gate apply(Gate gate){return new Gate(gateId,true);} }
    record Guarded(String stateId,String gateId,boolean retry) {
        @AssertLegal void check(Gate gate) {if(gate.closed())throw REJECTED;}
        @InterceptApply(assertCurrent=AssertCurrent.ENABLED) Object intercept(State state) {
            Runnable action=race.getAndSet(null);if(action!=null)action.run();
            return retry?new Update(stateId):new AcceptUpdate(stateId);
        }
    }
    record AcceptUpdate(String stateId) {
        @Apply(conflictPolicy=io.fluxzero.common.api.modeling.ModelConflictPolicy.ACCEPT)
        State apply(State state) {return new State(stateId,state.count()+1);}
    }

    @Model record Other(@EntityId String otherId) {
        @AssertLegal void check(Multi input) {calls.add("other:"+calls.size());}
    }
    record Multi(String stateId,String otherId) {
        @AssertLegal void check(State state) {calls.add("multi:"+calls.size());}
        @InterceptApply(assertCurrent=AssertCurrent.ENABLED) Message intercept() {calls.add("wrapper");return new Message(this);}
        @Apply State change(State state){return state;}
        @Apply Other change(Other other){return other;}
    }

    @Model record State(@EntityId String stateId, int count) {}
    record Seed(String stateId) { @Apply State apply() { return new State(stateId,0); } }
    record Update(String stateId) {
        @AssertLegal void check(State state) { calls.add("update:"+state.count()); }
        @Apply State apply(State state) { return new State(stateId,state.count()+1); }
    }
    record Retained(String stateId,boolean replace) {
        @AssertLegal void check(State state) { calls.add("retained:"+replace+":"+state.count()); }
        @AssertLegal(afterHandler=true) void after(State state) {calls.add("retained-after:"+replace+":"+state.count());}
        @InterceptApply(assertCurrent=AssertCurrent.ENABLED) Object intercept(State state) {calls.add("retain");return replace?new Retained(stateId,false):this;}
        @Apply State apply(State state) {return new State(stateId,state.count()+1);}
    }

    @ParameterizedTest @CsvSource({
            "fluxzero.interceptApply.assertCurrent, true, true", "fluxzero.interceptApply.assertCurrent, false, false",
            "fluxzero.defaults.version, 2026.10.04, true", "fluxzero.defaults.version, 2026.10.03, false"})
    void theApplicationDecidesWhetherInputIsCheckedBeforeItsInterceptor(String property, String value, boolean checked) {
        fixture(false, Map.of(property, value)).whenExecuting(fc -> Fluxzero.assertAndApply(new ByDefault("state")))
                .expectSuccessfulResult();
        assertEquals(checked ? List.of("default", "intercept") : List.of("intercept"), calls);
    }

    record ByDefault(String stateId) {
        @AssertLegal void check(State state) { calls.add("default"); }
        @InterceptApply Object intercept() { calls.add("intercept"); return null; }
    }
}
