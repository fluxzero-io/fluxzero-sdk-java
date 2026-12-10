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
import io.fluxzero.sdk.tracking.handling.Association;
import io.fluxzero.sdk.tracking.handling.IllegalCommandException;
import jakarta.annotation.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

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

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void ruleRequiringTheModelIsSkippedForANullAssociationProperty(boolean async) {
        fixture(async).whenCommand(new Guarantee("l", null)).expectSuccessfulResult().expectNoErrors();
        assertEquals(List.of(), calls);
        assertEquals("l", Fluxzero.loadGraph("l", Loan.class).get().loanId());
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void ruleRequiringTheModelIsSkippedForAMissingModelAsBefore(boolean async) {
        fixture(async).whenCommand(new Borrow("l", "ghost")).expectSuccessfulResult().expectNoErrors();
        fixture.whenCommand(new Guarantee("l2", "ghost")).expectSuccessfulResult().expectNoErrors();
        assertEquals(List.of(), calls);
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void ruleStillRunsForAPresentModel(boolean async) {
        fixture(async).whenCommand(new Borrow("l", "active")).expectSuccessfulResult().expectNoErrors();
        fixture.whenCommand(new Guarantee("l2", "active")).expectSuccessfulResult().expectNoErrors();
        assertEquals(List.of("member:active", "guarantor:active"), calls);
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void ruleStillRejectsThroughTheDefaultProperty(boolean async) {
        fixture(async).whenCommand(new Borrow("l", "suspended"))
                .expectExceptionalResult(IllegalCommandException.class).expectNoEvents();
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void ruleStillRejectsThroughTheAssociationProperty(boolean async) {
        fixture(async).whenCommand(new Guarantee("l", "suspended"))
                .expectExceptionalResult(IllegalCommandException.class).expectNoEvents();
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void nullableRuleRunsWithNullForANullDefaultProperty(boolean async) {
        fixture(async).whenCommand(new BorrowOptional("l", null)).expectSuccessfulResult().expectNoErrors();
        assertEquals(List.of("member:null"), calls);
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void nullableRuleRunsWithNullForANullAssociationProperty(boolean async) {
        fixture(async).whenCommand(new GuaranteeOptional("l", null)).expectSuccessfulResult().expectNoErrors();
        assertEquals(List.of("guarantor:null"), calls);
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void applyRequiringTheModelStillRejectsANullId(boolean async) {
        fixture(async).whenCommand(new Renew("l", null)).expectExceptionalResult(Exception.class).expectNoEvents();
        assertEquals(List.of(), calls);
        assertTrue(Fluxzero.loadGraph("l", Loan.class).isEmpty());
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
    record Guarantee(String loanId, String guarantorId) {
        @AssertLegal void assertNotSuspended(@Association("guarantorId") Member guarantor) { check("guarantor", guarantor); }
        @Apply Loan apply() { return new Loan(loanId); }
    }
    record BorrowOptional(String loanId, String memberId) {
        @AssertLegal void assertNotSuspended(@Nullable Member member) { check("member", member); }
        @Apply Loan apply() { return new Loan(loanId); }
    }
    record GuaranteeOptional(String loanId, String guarantorId) {
        @AssertLegal void assertNotSuspended(@Association("guarantorId") @Nullable Member guarantor) {
            check("guarantor", guarantor);
        }
        @Apply Loan apply() { return new Loan(loanId); }
    }
    record Renew(String loanId, String memberId) {
        @Apply Loan apply(Member member) {
            calls.add("apply");
            return new Loan(loanId);
        }
    }

    static void check(String role, Member member) {
        calls.add(role + ":" + (member == null ? null : member.memberId()));
        if (member != null && member.suspended()) { throw new IllegalCommandException("Member is suspended"); }
    }
}
