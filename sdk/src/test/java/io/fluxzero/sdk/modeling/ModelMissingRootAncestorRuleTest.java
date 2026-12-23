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
import io.fluxzero.sdk.persisting.eventsourcing.InterceptApply;
import io.fluxzero.sdk.test.TestFixture;
import io.fluxzero.sdk.tracking.handling.IllegalCommandException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A rule that needs an ancestor of a Model that does not exist is skipped, so the apply reports the missing Model.
 * An ancestor type that an existing Model cannot reach remains a configuration error.
 */
class ModelMissingRootAncestorRuleTest {
    static final List<String> calls = new CopyOnWriteArrayList<>();
    TestFixture fixture;

    TestFixture fixture(boolean async) {
        fixture = async ? TestFixture.createAsync() : TestFixture.create();
        fixture.givenCommands(new Join("m", false), new Join("s", true), new Lend("l", "m"), new Lend("ls", "s"),
                              new OpenDesk("d"), new CreateTag("t", "alias"));
        calls.clear();
        return fixture;
    }

    @AfterEach void close() { if (fixture != null) { fixture.getFluxzero().close(); } }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void payloadRuleIsSkippedWhenItsModelDoesNotExist(boolean async) {
        fixture(async).whenCommand(new Renew("ghost")).expectExceptionalResult(Entity.NOT_FOUND_EXCEPTION);
        assertEquals(List.of(), calls);
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void modelRuleIsSkippedWhenItsModelDoesNotExist(boolean async) {
        fixture(async).whenCommand(new Extend("ghost")).expectExceptionalResult(Entity.NOT_FOUND_EXCEPTION);
        assertEquals(List.of(), calls);
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void rulesAreSkippedWhenTheIdIsOnlyAnAliasOfAnotherModelType(boolean async) {
        fixture(async).whenCommand(new Renew("alias")).expectExceptionalResult(Entity.NOT_FOUND_EXCEPTION);
        fixture.whenCommand(new Extend("alias")).expectExceptionalResult(Entity.NOT_FOUND_EXCEPTION);
        assertEquals(List.of(), calls);
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void creationUnderAnAliasOfAnotherModelTypeSkipsTheRuleLikeAnyCreation(boolean async) {
        fixture(async).whenCommand(new OpenChecked("unused")).expectSuccessfulResult().expectNoErrors();
        fixture.whenCommand(new OpenChecked("alias")).expectSuccessfulResult().expectNoErrors()
                .expectThat(fc -> {
                    assertEquals(new Desk("alias", 0), fc.modelRepository().load("alias", Desk.class).get());
                    assertEquals(new Tag("t", "alias"), fc.modelRepository().load("t", Tag.class).get());
                });
        assertEquals(List.of(), calls);
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void anotherExistingTargetKeepsTheErrorBesideAnAliasOfAnotherModelType(boolean async) {
        fixture(async).whenCommand(new AuditAndLend("d", "alias")).expectExceptionalResult(Exception.class)
                .expectNoEvents();
        assertEquals(List.of(), calls);
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void rulesStillRunThroughTheAncestorOfAnExistingModel(boolean async) {
        fixture(async).whenCommand(new Renew("l")).expectSuccessfulResult().expectNoErrors();
        fixture.whenCommand(new Extend("l")).expectSuccessfulResult().expectNoErrors();
        assertEquals(List.of("payload:m", "model:m"), calls);
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void payloadRuleStillRejectsThroughTheAncestor(boolean async) {
        fixture(async).whenCommand(new Renew("ls")).expectExceptionalResult(IllegalCommandException.class);
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void anAncestorTypeAnExistingModelCannotReachRemainsAnError(boolean async) {
        fixture(async).whenCommand(new Audit("d")).expectExceptionalResult(Exception.class);
        assertEquals(List.of(), calls);
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void anApplyThatNeedsTheAncestorStillFailsInsteadOfBeingDropped(boolean async) {
        fixture(async).whenCommand(new Touch("ghost")).expectExceptionalResult(Exception.class).expectNoEvents();
        assertEquals(List.of(), calls);
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void anInterceptorThatNeedsTheAncestorIsNotBypassed(boolean async) {
        fixture(async).whenCommand(new Guarded("ghost")).expectExceptionalResult(Exception.class)
                .expectNoEvents();
        assertEquals(List.of(), calls);
    }

    @Model(searchable = false)
    record Member(@EntityId String memberId, boolean suspended) {}
    @Model(searchable = false)
    record Loan(@EntityId String loanId, @Parent(Member.class) String memberId, int renewals) {
        @AssertLegal void assertMemberNotSuspended(Extend extend, Member member) { check("model", member); }
    }
    @Model(searchable = false)
    record Desk(@EntityId String deskId, int audits) {}
    @Model(searchable = false)
    record Tag(@EntityId String tagId, @Alias String label) {}
    record CreateTag(String tagId, String label) { @Apply Tag apply() { return new Tag(tagId, label); } }
    record OpenChecked(String deskId) {
        @AssertLegal void assertMemberNotSuspended(Member member) { check("open", member); }
        @Apply Desk apply() { return new Desk(deskId, 0); }
    }
    record AuditAndLend(String deskId, String loanId) {
        @AssertLegal void assertMemberNotSuspended(Member member) { check("both", member); }
        @Apply Desk apply(Desk desk) { return new Desk(deskId, desk.audits() + 1); }
        @Apply Loan apply() { return new Loan(loanId, null, 0); }
    }
    record Join(String memberId, boolean suspended) { @Apply Member apply() { return new Member(memberId, suspended); } }
    record Lend(String loanId, String memberId) { @Apply Loan apply() { return new Loan(loanId, memberId, 0); } }
    record OpenDesk(String deskId) { @Apply Desk apply() { return new Desk(deskId, 0); } }
    record Renew(String loanId) {
        @AssertLegal void assertMemberNotSuspended(Member member) { check("payload", member); }
        @Apply Loan apply(Loan loan) { return new Loan(loanId, loan.memberId(), loan.renewals() + 1); }
    }
    record Extend(String loanId) {
        @Apply Loan apply(Loan loan) { return new Loan(loanId, loan.memberId(), loan.renewals() + 1); }
    }
    record Touch(String loanId) {
        @Apply Member apply(@jakarta.annotation.Nullable Loan loan, Member member) {
            calls.add("touch");
            return member;
        }
    }
    record Guarded(String loanId) {
        @InterceptApply Object intercept(@jakarta.annotation.Nullable Loan loan, Member member) {
            calls.add("intercept");
            return member.suspended() ? null : this;
        }
        @Apply Loan apply(@jakarta.annotation.Nullable Loan loan) {
            calls.add("apply");
            return new Loan(loanId, "m", 0);
        }
    }
    record Audit(String deskId) {
        @AssertLegal void assertMemberNotSuspended(Member member) { check("audit", member); }
        @Apply Desk apply(Desk desk) { return new Desk(deskId, desk.audits() + 1); }
    }

    static void check(String origin, Member member) {
        calls.add(origin + ":" + member.memberId());
        if (member.suspended()) { throw new IllegalCommandException("Member is suspended"); }
    }
}
