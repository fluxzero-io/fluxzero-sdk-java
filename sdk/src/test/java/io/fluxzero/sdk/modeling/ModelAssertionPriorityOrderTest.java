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

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void priorityOrdersCascadingRulesOfTheModelAndItsParentAmongAllRules(boolean async) {
        fixture(async).givenCommands(new Open("branch", false), new Shelve("copy", "branch"));
        calls.clear();
        fixture.whenCommand(new Move("copy")).expectSuccessfulResult().expectNoErrors();
        assertEquals(List.of("parent:cascade:highest", "payload:high", "own:cascade:1",
                             "own:cascade:default", "parent:cascade:default", "payload:default", "model:default",
                             "parent:cascade:low", "payload:lowest",
                             "after:parent:cascade:highest", "after:payload:high",
                             "after:own:cascade:default", "after:parent:cascade:default", "after:payload:default",
                             "after:model:default", "after:parent:cascade:low"), calls);
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void theFirstRefusalByPriorityDecidesTheError(boolean async) {
        fixture(async).givenCommands(new Open("closed", true), new Shelve("copy", "closed"));
        fixture.whenCommand(new Take("copy", false)).expectExceptionalResult(PAYLOAD).expectNoEvents();
        fixture.whenExecuting(fc -> io.fluxzero.sdk.Fluxzero.assertLegal(new Take("copy", false)))
                .expectExceptionalResult(PAYLOAD).expectNoEvents();
        fixture.whenCommand(new Take("copy", true)).expectExceptionalResult(BRANCH).expectNoEvents();
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void theParentOfANewChildIsCheckedAfterTheRulesOfTheCommand(boolean async) {
        fixture(async).givenCommands(new Open("branch", false));
        calls.clear();
        fixture.whenCommand(new Acquire("new", "branch")).expectSuccessfulResult().expectNoErrors();
        assertEquals(List.of("own:payload:lowest", "parent:cascade:highest", "parent:cascade:default",
                             "parent:cascade:low", "after:parent:cascade:highest", "after:parent:cascade:default",
                             "after:own:payload", "after:parent:cascade:low"), calls);
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void afterHandlerRulesAreOrderedWithinEachPartOfASplitCommand(boolean async) {
        fixture(async).givenCommands(new Open("branch", false), new Shelve("copy", "branch"),
                                     new Shelve("second", "branch"));
        calls.clear();
        fixture.whenCommand(new TouchBoth("copy", "second")).expectSuccessfulResult().expectNoErrors();
        assertEquals(List.of("after:parent:cascade:highest", "after:parent:cascade:default", "after:copy",
                             "after:parent:cascade:low",
                             "after:parent:cascade:highest", "after:parent:cascade:default", "after:second",
                             "after:parent:cascade:low"),
                     calls.stream().filter(call -> call.startsWith("after:")).toList());
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void anApplyThatEnablesAncestorValidationKeepsTheOrder(boolean async) {
        fixture(async).givenCommands(new Open("closed", true), new Shelve("copy", "closed"));
        calls.clear();
        fixture.whenCommand(new Enable("copy")).expectExceptionalResult(BRANCH).expectNoEvents();
        assertEquals(List.of("parent:cascade:highest", "parent:cascade:default"), calls);
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void priorityOrdersTheRulesOfSeveralParentsBeforeAndAfterTheApply(boolean async) {
        fixture(async).givenCommands(new AddRoot("root"), new AddMiddle("middle", "root"));
        calls.clear();
        fixture.whenCommand(new AddLeaf("leaf", "middle")).expectSuccessfulResult().expectNoErrors();
        assertEquals(List.of("leaf:payload", "middle:200", "root:100", "middle:0"), calls);
        calls.clear();
        fixture.whenCommand(new TouchLeaf("leaf")).expectSuccessfulResult().expectNoErrors();
        assertEquals(List.of("middle:200", "root:100", "middle:0", "leaf:payload"), calls);
    }

    static final IllegalCommandException PAYLOAD = new IllegalCommandException("payload");
    static final IllegalCommandException BRANCH = new IllegalCommandException("branch");

    interface CopyChange {}
    interface LeafChange {}

    @Model(searchable = false)
    record Root(@EntityId String rootId) {
        @AssertLegal(cascade = true, priority = 100, allowedClasses = LeafChange.class)
        void check() { calls.add("root:100"); }
    }
    @Model(searchable = false)
    record Middle(@EntityId String middleId, @Parent(Root.class) String rootId) {
        @AssertLegal(cascade = true, priority = 200, allowedClasses = LeafChange.class)
        void high() { calls.add("middle:200"); }
        @AssertLegal(cascade = true, allowedClasses = LeafChange.class) void normal() { calls.add("middle:0"); }
    }
    @Model(searchable = false)
    record Leaf(@EntityId String leafId, @Parent(Middle.class) String middleId, int touched) {}
    record AddRoot(String rootId) { @Apply Root apply() { return new Root(rootId); } }
    record AddMiddle(String middleId, String rootId) {
        @Apply Middle apply() { return new Middle(middleId, rootId); }
    }
    record AddLeaf(String leafId, String middleId) implements LeafChange {
        @AssertLegal void check() { calls.add("leaf:payload"); }
        @Apply Leaf apply() { return new Leaf(leafId, middleId, 0); }
    }
    record TouchLeaf(String leafId) implements LeafChange {
        @AssertLegal void check() { calls.add("leaf:payload"); }
        @Apply Leaf apply(Leaf leaf) { return new Leaf(leafId, leaf.middleId(), leaf.touched() + 1); }
    }

    @Model(searchable = false)
    record Branch(@EntityId String branchId, boolean closed) {
        @AssertLegal(cascade = true, priority = 10, allowedClasses = CopyChange.class) void highest() {
            calls.add("parent:cascade:highest");
        }
        @AssertLegal(cascade = true, allowedClasses = CopyChange.class) void normal() {
            calls.add("parent:cascade:default");
            if (closed) { throw BRANCH; }
        }
        @AssertLegal(cascade = true, priority = -5, allowedClasses = CopyChange.class) void low() {
            calls.add("parent:cascade:low");
        }
        @AssertLegal(cascade = true, priority = 10, afterHandler = true, allowedClasses = CopyChange.class)
        void afterHighest() { calls.add("after:parent:cascade:highest"); }
        @AssertLegal(cascade = true, afterHandler = true, allowedClasses = CopyChange.class)
        void afterNormal() { calls.add("after:parent:cascade:default"); }
        @AssertLegal(cascade = true, priority = -5, afterHandler = true, allowedClasses = CopyChange.class)
        void afterLow() { calls.add("after:parent:cascade:low"); }
    }
    @Model(searchable = false)
    record Copy(@EntityId String copyId, @Parent(Branch.class) String branchId, int moves) {
        @AssertLegal(cascade = true, priority = 1) void cascadeFirst(Move move) { calls.add("own:cascade:1"); }
        @AssertLegal(cascade = true) void cascade(Move move) { calls.add("own:cascade:default"); }
        @AssertLegal void ordinary(Move move) { calls.add("model:default"); }
        @AssertLegal(cascade = true, afterHandler = true) void afterCascade(Move move) {
            calls.add("after:own:cascade:default");
        }
        @AssertLegal(afterHandler = true) void afterOrdinary(Move move) { calls.add("after:model:default"); }
    }
    record Open(String branchId, boolean closed) { @Apply Branch apply() { return new Branch(branchId, closed); } }
    record Shelve(String copyId, String branchId) { @Apply Copy apply() { return new Copy(copyId, branchId, 0); } }
    record Acquire(String copyId, String branchId) implements CopyChange {
        @AssertLegal(priority = AssertLegal.LOWEST_PRIORITY) void check() { calls.add("own:payload:lowest"); }
        @AssertLegal(afterHandler = true) void after() { calls.add("after:own:payload"); }
        @Apply Copy apply() { return new Copy(copyId, branchId, 0); }
    }
    record Move(String copyId) implements CopyChange {
        @AssertLegal(priority = 5) void high() { calls.add("payload:high"); }
        @AssertLegal void normal() { calls.add("payload:default"); }
        @AssertLegal(priority = AssertLegal.LOWEST_PRIORITY) void lowest() { calls.add("payload:lowest"); }
        @AssertLegal(priority = 5, afterHandler = true) void afterHigh() { calls.add("after:payload:high"); }
        @AssertLegal(afterHandler = true) void afterNormal() { calls.add("after:payload:default"); }
        @Apply Copy apply(Copy copy) { return new Copy(copyId, copy.branchId(), copy.moves() + 1); }
    }
    record Take(String copyId, boolean allowed) implements CopyChange {
        @AssertLegal(priority = AssertLegal.HIGHEST_PRIORITY) void check() { if (!allowed) { throw PAYLOAD; } }
        @Apply Copy apply(Copy copy) { return copy; }
    }
    record Enable(String copyId) implements CopyChange {
        @AssertLegal void check() { throw PAYLOAD; }
        @Apply(ancestorValidation = AncestorValidation.ENABLED) Copy apply(Copy copy) {
            return new Copy(copyId, copy.branchId(), copy.moves() + 1);
        }
    }
    record TouchCopy(String copyId) implements CopyChange {
        @AssertLegal(afterHandler = true) void after() { calls.add("after:" + copyId); }
        @Apply Copy apply(Copy copy) { return new Copy(copyId, copy.branchId(), copy.moves() + 1); }
    }
    record TouchBoth(String first, String second) {
        @io.fluxzero.sdk.persisting.eventsourcing.InterceptApply List<TouchCopy> split() {
            return List.of(new TouchCopy(first), new TouchCopy(second));
        }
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
