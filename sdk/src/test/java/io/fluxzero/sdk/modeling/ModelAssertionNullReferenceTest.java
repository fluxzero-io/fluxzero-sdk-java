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
import io.fluxzero.sdk.tracking.handling.IllegalCommandException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A null ID property marks an optional Model reference for {@code @AssertLegal}: a rule that requires the Model is
 * skipped as it is for a missing Model, and a rule with a nullable parameter runs with {@code null}.
 */
class ModelAssertionNullReferenceTest {
    static final List<String> calls = new CopyOnWriteArrayList<>();
    TestFixture fixture;

    TestFixture fixture(boolean async) {
        fixture = async ? TestFixture.createAsync() : TestFixture.create();
        fixture.givenCommands(new Join("active", false), new Join("suspended", true));
        calls.clear();
        return fixture;
    }

    @AfterEach void close() { if (fixture != null) { fixture.getFluxzero().close(); } }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void ruleRequiringTheModelIsSkippedForANullDefaultProperty(boolean async) {
        fixture(async).whenCommand(new Borrow("l", null)).expectSuccessfulResult().expectNoErrors();
        assertEquals(List.of(), calls);
        assertEquals("l", Fluxzero.loadGraph("l", Loan.class).get().loanId());
    }

    @Model(searchable = false)
    record Member(@EntityId String memberId, boolean suspended) {}
    @Model(searchable = false)
    record Loan(@EntityId String loanId) {}
    record Join(String memberId, boolean suspended) { @Apply Member apply() { return new Member(memberId, suspended); } }

    record Borrow(String loanId, String memberId) {
        @AssertLegal void assertNotSuspended(Member member) { check("member", member); }
        @Apply Loan apply() { return new Loan(loanId); }
    }

    static void check(String role, Member member) {
        calls.add(role + ":" + (member == null ? null : member.memberId()));
        if (member != null && member.suspended()) { throw new IllegalCommandException("Member is suspended"); }
    }
}
