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

import io.fluxzero.sdk.persisting.eventsourcing.Apply;
import io.fluxzero.sdk.test.TestFixture;
import io.fluxzero.sdk.tracking.handling.IllegalCommandException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * {@code @AssertLegal(priority)} orders rules declared on the payload and on the Model together. At equal priority
 * payload rules keep preceding Model rules.
 */
class ModelAssertionPriorityOrderTest {
    static final List<String> calls = new CopyOnWriteArrayList<>();
    TestFixture fixture;

    TestFixture fixture(boolean async) {
        fixture = async ? TestFixture.createAsync() : TestFixture.create();
        fixture.givenCommands(new Lend("l", false), new Lend("frozen", true));
        calls.clear();
        return fixture;
    }

    @AfterEach void close() { if (fixture != null) { fixture.getFluxzero().close(); } }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void higherPriorityOrdersAcrossPayloadAndModelInBothPhases(boolean async) {
        fixture(async).whenCommand(new Renew("l")).expectSuccessfulResult().expectNoErrors();
        assertEquals(List.of("model:highest", "payload:high", "payload:default", "model:default", "model:low",
                             "payload:lowest",
                             "after:model:highest", "after:payload:default", "after:model:default"), calls);
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void aHighPriorityModelRuleRejectsBeforeADefaultPayloadRule(boolean async) {
        fixture(async).whenCommand(new Renew("frozen")).expectExceptionalResult(IllegalCommandException.class)
                .expectNoEvents();
        assertEquals(List.of("model:highest"), calls);
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void withoutPrioritiesPayloadRulesPrecedeModelRules(boolean async) {
        fixture(async).whenCommand(new Touch("l")).expectSuccessfulResult().expectNoErrors();
        assertEquals(List.of("touch:payload", "touch:model", "after:touch:payload", "after:touch:model"), calls);
    }

    @Model(searchable = false)
    record Loan(@EntityId String loanId, boolean frozen, int renewals) {
        @AssertLegal(priority = AssertLegal.HIGHEST_PRIORITY) void assertNotFrozen(Renew renew) {
            calls.add("model:highest");
            if (frozen) { throw new IllegalCommandException("Returned loans are frozen"); }
        }
        @AssertLegal void modelDefault(Renew renew) { calls.add("model:default"); }
        @AssertLegal(priority = -5) void modelLow(Renew renew) { calls.add("model:low"); }
        @AssertLegal(priority = AssertLegal.HIGHEST_PRIORITY, afterHandler = true) void afterHighest(Renew renew) {
            calls.add("after:model:highest");
        }
        @AssertLegal(afterHandler = true) void afterDefault(Renew renew) { calls.add("after:model:default"); }
        @AssertLegal void touched(Touch touch) { calls.add("touch:model"); }
        @AssertLegal(afterHandler = true) void afterTouched(Touch touch) { calls.add("after:touch:model"); }
    }
    record Lend(String loanId, boolean frozen) { @Apply Loan apply() { return new Loan(loanId, frozen, 0); } }
    record Renew(String loanId) {
        @AssertLegal(priority = 5) void payloadHigh() { calls.add("payload:high"); }
        @AssertLegal void payloadDefault() { calls.add("payload:default"); }
        @AssertLegal(priority = AssertLegal.LOWEST_PRIORITY) void payloadLowest() { calls.add("payload:lowest"); }
        @AssertLegal(afterHandler = true) void afterDefault() { calls.add("after:payload:default"); }
        @Apply Loan apply(Loan loan) { return new Loan(loanId, loan.frozen(), loan.renewals() + 1); }
    }
    record Touch(String loanId) {
        @AssertLegal void payload() { calls.add("touch:payload"); }
        @AssertLegal(afterHandler = true) void afterPayload() { calls.add("after:touch:payload"); }
        @Apply Loan apply(Loan loan) { return new Loan(loanId, loan.frozen(), loan.renewals()); }
    }
}
