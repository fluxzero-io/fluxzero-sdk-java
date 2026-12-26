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
import io.fluxzero.sdk.persisting.eventsourcing.InterceptApply;
import io.fluxzero.sdk.test.TestFixture;
import io.fluxzero.sdk.tracking.handling.Association;
import io.fluxzero.sdk.tracking.handling.IllegalCommandException;
import jakarta.annotation.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A Model's own handler methods take part in payloads whose handlers target or read it, whether the payload carries
 * a plain or a typed ID and whether or not the Model class is registered as a handler.
 */
class ModelTargetAssertionDiscoveryTest {
    static final List<String> calls = new CopyOnWriteArrayList<>();
    TestFixture fixture;

    static Stream<Arguments> modes() {
        return Stream.of(false, true).flatMap(async -> Stream.of(false, true)
                .map(registered -> Arguments.of(async, registered)));
    }

    TestFixture fixture(boolean async, Class<?>... handlers) {
        Object[] targets = handlers;
        fixture = async ? TestFixture.createAsync(targets) : TestFixture.create(targets);
        calls.clear();
        return fixture;
    }

    TestFixture notes(boolean async, boolean registered) {
        return registered ? fixture(async, Note.class) : fixture(async);
    }

    TestFixture pads(boolean async, boolean registered) {
        return registered ? fixture(async, Pad.class) : fixture(async);
    }

    @AfterEach void close() { if (fixture != null) { fixture.getFluxzero().close(); } }

    /*
        Plain String ID
     */

    @ParameterizedTest @MethodSource("modes")
    void plainIdRulesRejectAnUpdateOfTheTargetedModel(boolean async, boolean registered) {
        notes(async, registered).givenCommands(new CreateNote("n", true)).whenCommand(new EditNote("n"))
                .expectExceptionalResult(IllegalCommandException.class).expectNoEvents();
        assertTrue(Fluxzero.loadGraph("n", Note.class).get().locked());
    }

    @ParameterizedTest @MethodSource("modes")
    void plainIdRulesRunOncePerSelectedPayloadInDeclaredPhase(boolean async, boolean registered) {
        notes(async, registered).givenCommands(new CreateNote("n", false));
        calls.clear();
        fixture.whenCommand(new EditNote("n")).expectSuccessfulResult().expectNoErrors();
        assertEquals(List.of("noArg:0", "payload:EditNote:0", "allowed:0", "after:1"), calls);
    }

    @ParameterizedTest @MethodSource("modes")
    void plainIdRulesRespectPayloadTypeAndAllowedClasses(boolean async, boolean registered) {
        notes(async, registered).givenCommands(new CreateNote("n", false));
        calls.clear();
        fixture.whenCommand(new TouchNote("n")).expectSuccessfulResult().expectNoErrors();
        assertEquals(List.of("noArg:0", "after:1"), calls);
    }

    @ParameterizedTest @MethodSource("modes")
    void plainIdAfterHandlerRuleSeesTheAppliedState(boolean async, boolean registered) {
        notes(async, registered).givenCommands(new CreateNote("n", false)).whenCommand(new LockNote("n", 99))
                .expectExceptionalResult(IllegalCommandException.class).expectNoEvents();
        assertEquals(0, Fluxzero.loadGraph("n", Note.class).get().edits());
    }

    @ParameterizedTest @MethodSource("modes")
    void plainIdUpsertCreatesFreelyAndIsGuardedOnceTheModelExists(boolean async, boolean registered) {
        notes(async, registered).whenCommand(new PutNote("n", true)).expectSuccessfulResult().expectNoErrors();
        assertEquals(List.of("after:0"), calls);
        fixture.whenCommand(new PutNote("n", false)).expectExceptionalResult(IllegalCommandException.class);
        assertTrue(Fluxzero.loadGraph("n", Note.class).get().locked());
    }

    @ParameterizedTest @MethodSource("modes")
    void plainIdCascadingRuleGuardsItsOwnModelAndDescendants(boolean async, boolean registered) {
        (registered ? fixture(async, Folder.class, Sheet.class) : fixture(async))
                .givenCommands(new CreateFolder("f", false), new CreateSheet("s", "f"), new CloseFolder("f"))
                .whenCommand(new TouchSheet("s")).expectExceptionalResult(IllegalCommandException.class);
        fixture.whenCommand(new CloseFolder("f")).expectExceptionalResult(IllegalCommandException.class);
    }

    @ParameterizedTest @MethodSource("modes")
    void plainIdAssertionFieldsDelegateAsBefore(boolean async, boolean registered) {
        (registered ? fixture(async, Vault.class) : fixture(async)).givenCommands(new CreateVault("v", new Seal(true)))
                .whenCommand(new OpenVault("v")).expectExceptionalResult(IllegalCommandException.class);
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void higherPriorityModelRuleRejectsBeforeThePayloadRule(boolean async) {
        fixture(async).givenCommands(new CreateNote("n", true)).whenCommand(new CheckedEditNote("n"))
                .expectExceptionalResult(IllegalCommandException.class);
        assertTrue(calls.contains("noArg:0"));
        assertTrue(!calls.contains("command:0"));
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void payloadRuleOnPlainIdModelStillRuns(boolean async) {
        fixture(async).givenCommands(new CreateNote("n", false)).whenCommand(new CheckedEditNote("n"))
                .expectSuccessfulResult().expectNoErrors();
        assertTrue(calls.contains("command:0"));
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void plainIdReceiverApplyFollowsThePayloadApplyWithoutRegistration(boolean async) {
        fixture(async).givenCommands(new CreateMemo("m")).whenCommand(new EditMemo("m"))
                .expectSuccessfulResult().expectNoErrors();
        assertEquals(List.of("memoAny:0", "memoRule:0", "memoApply:1"), calls);
        assertEquals(11, Fluxzero.loadGraph("m", Memo.class).get().edits());
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void registeredReceiverApplyFollowsThePayloadApplyOnce(boolean async) {
        fixture(async, Memo.class).givenCommands(new CreateMemo("m")).whenCommand(new EditMemo("m"))
                .expectSuccessfulResult().expectNoErrors();
        assertEquals(List.of("memoAny:0", "memoRule:0", "memoApply:1"), calls);
        assertEquals(11, Fluxzero.loadGraph("m", Memo.class).get().edits());
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void plainIdReceiverApplyIsReplayedWithoutRegistration(boolean async) {
        fixture(async).givenCommands(new CreateMemo("m")).whenCommand(new EditMemo("m"))
                .expectSuccessfulResult().expectNoErrors();
        assertEquals(11, Fluxzero.loadModel("m", Memo.class).get().edits());
        fixture.getFluxzero().cache().clear();
        calls.clear();
        // Two applies changed the Model, so a cold read takes the state that live handling produced from the event.
        assertEquals(11, Fluxzero.loadModel("m", Memo.class).get().edits());
        assertEquals(List.of(), calls);
    }

    @ParameterizedTest @MethodSource("modes")
    void plainIdReceiverInterceptRunsBeforeThePayloadApply(boolean async, boolean registered) {
        (registered ? fixture(async, Memo.class) : fixture(async)).givenCommands(new CreateMemo("m"))
                .whenCommand(new SetMemo("m", 0)).expectSuccessfulResult().expectNoErrors().expectNoEvents();
        assertTrue(calls.contains("memoIntercept:0"));
        fixture.whenCommand(new SetMemo("m", 5)).expectSuccessfulResult().expectNoErrors();
        assertEquals(5, Fluxzero.loadGraph("m", Memo.class).get().edits());
    }

    @ParameterizedTest @MethodSource("modes")
    void plainIdRulesGuardAModelThatAHandlerOnlyReads(boolean async, boolean registered) {
        (registered ? fixture(async, Memo.class) : fixture(async)).givenCommands(new CreateMemo("m"));
        calls.clear();
        fixture.whenCommand(new PinMemo("p", "m")).expectSuccessfulResult().expectNoErrors();
        assertEquals(List.of("memoAny:0"), calls);
        assertEquals(0, Fluxzero.loadGraph("m", Memo.class).get().edits());
    }

    @ParameterizedTest @MethodSource("modes")
    void plainIdModelMethodsBindThroughTheSingleAssociationOfThePayload(boolean async, boolean registered) {
        (registered ? fixture(async, Order.class) : fixture(async)).givenCommands(new CreateOrder("o", false));
        calls.clear();
        fixture.whenCommand(new ShipOrder("o")).expectSuccessfulResult().expectNoErrors();
        assertEquals(List.of("orderRule:0", "orderAfter:1"), calls);
        fixture.givenCommands(new CreateOrder("held", true)).whenCommand(new ShipOrder("held"))
                .expectExceptionalResult(IllegalCommandException.class);
        assertEquals(0, Fluxzero.loadGraph("held", Order.class).get().shipments());
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void collectionResultsRunTheirModelsOwnMethodsPerElement(boolean async) {
        fixture(async).whenCommand(new CreateTags(List.of("a", "b"))).expectSuccessfulResult().expectNoErrors();
        assertEquals(List.of("tagApply:a", "tagApply:b", "tagAfter:a:1", "tagAfter:b:1"), calls);
        assertEquals(1, Fluxzero.loadGraph("b", Tag.class).get().uses());
        fixture.getFluxzero().cache().clear();
        // A cold read replays the event and must reconstruct the state that live handling produced.
        assertEquals(1, Fluxzero.loadModel("b", Tag.class).get().uses());
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void collectionResultsAreGuardedByTheirPreviousAndResultingState(boolean async) {
        fixture(async).givenCommands(new CreateTags(List.of("a", "b")));
        calls.clear();
        fixture.whenCommand(new UseTags(List.of("a", "b"), 1)).expectSuccessfulResult().expectNoErrors();
        assertEquals(List.of("tagBefore:a:1", "tagBefore:b:1", "tagAfter:a:2", "tagAfter:b:2"), calls);
        fixture.whenCommand(new UseTags(List.of("a"), 100)).expectExceptionalResult(IllegalCommandException.class);
        assertEquals(2, Fluxzero.loadGraph("a", Tag.class).get().uses());
        fixture.givenCommands(new RetireTag("b")).whenCommand(new UseTags(List.of("a", "b"), 1))
                .expectExceptionalResult(IllegalCommandException.class);
        assertEquals(2, Fluxzero.loadGraph("a", Tag.class).get().uses());
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void dynamicResultsRunTheirModelsOwnMethods(boolean async) {
        fixture(async).whenCommand(new CreateAnyTag("a")).expectSuccessfulResult().expectNoErrors();
        assertEquals(List.of("tagAfter:a:0"), calls);
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void targetsWithoutDirectPayloadIdentityKeepTheirExistingPlan(boolean async) {
        fixture(async).givenCommands(new CreateMemos(List.of("a", "b")), new CopyMemo("a", "c"))
                .whenCommand(new CopyMemo("c", "d")).expectSuccessfulResult().expectNoErrors();
        assertEquals(List.of(), calls);
        assertEquals(0, Fluxzero.loadGraph("b", Memo.class).get().edits());
        assertEquals(0, Fluxzero.loadGraph("d", Memo.class).get().edits());
    }

    /*
        Typed ID
     */

    @ParameterizedTest @MethodSource("modes")
    void typedIdRulesRejectAnUpdateOfTheTargetedModel(boolean async, boolean registered) {
        PadId id = new PadId("p");
        pads(async, registered).givenCommands(new CreatePad(id, true)).whenCommand(new EditPad(id))
                .expectExceptionalResult(IllegalCommandException.class).expectNoEvents();
    }

    @ParameterizedTest @MethodSource("modes")
    void typedIdRulesRunOncePerSelectedPayloadInDeclaredPhase(boolean async, boolean registered) {
        PadId id = new PadId("p");
        pads(async, registered).givenCommands(new CreatePad(id, false));
        calls.clear();
        fixture.whenCommand(new EditPad(id)).expectSuccessfulResult().expectNoErrors();
        assertEquals(List.of("noArg:0", "payload:EditPad:0", "allowed:0", "after:1"), calls);
        calls.clear();
        fixture.whenCommand(new TouchPad(id)).expectSuccessfulResult().expectNoErrors();
        assertEquals(List.of("noArg:1", "after:2"), calls);
    }

    @ParameterizedTest @MethodSource("modes")
    void typedIdAfterHandlerRuleSeesTheAppliedState(boolean async, boolean registered) {
        PadId id = new PadId("p");
        pads(async, registered).givenCommands(new CreatePad(id, false)).whenCommand(new LockPad(id, 99))
                .expectExceptionalResult(IllegalCommandException.class).expectNoEvents();
    }

    interface Edit {}

    @Model(searchable = false)
    record Note(@EntityId String noteId, boolean locked, int edits) {
        @AssertLegal(priority = 3)
        void assertUnlocked() {
            calls.add("noArg:" + edits);
            if (locked) { throw new IllegalCommandException("Note is locked"); }
        }

        @AssertLegal(priority = 2)
        void assertEdit(Edit edit) { calls.add("payload:" + edit.getClass().getSimpleName() + ":" + edits); }

        @AssertLegal(priority = 1, allowedClasses = Edit.class)
        void assertAllowed() { calls.add("allowed:" + edits); }

        @AssertLegal(afterHandler = true)
        void assertResult() {
            calls.add("after:" + edits);
            if (edits > 50) { throw new IllegalCommandException("Too many edits"); }
        }
    }

    record CreateNote(String noteId, boolean locked) { @Apply Note apply() { return new Note(noteId, locked, 0); } }
    record EditNote(String noteId) implements Edit {
        @Apply Note apply(Note note) { return new Note(noteId, note.locked(), note.edits() + 1); }
    }
    record TouchNote(String noteId) {
        @Apply Note apply(Note note) { return new Note(noteId, note.locked(), note.edits() + 1); }
    }
    record LockNote(String noteId, int edits) {
        @Apply Note apply(Note note) { return new Note(noteId, true, edits); }
    }
    record PutNote(String noteId, boolean locked) {
        @Apply Note apply(@Nullable Note note) { return new Note(noteId, locked, 0); }
    }
    record CheckedEditNote(String noteId) {
        @AssertLegal void assertUnlocked(Note note) {
            calls.add("command:" + note.edits());
            if (note.locked()) { throw new IllegalCommandException("Note is locked"); }
        }
        @Apply Note apply(Note note) { return new Note(noteId, false, note.edits() + 1); }
    }

    @Model(searchable = false)
    record Memo(@EntityId String memoId, int edits) {
        @AssertLegal void assertEditable(EditMemo edit) { calls.add("memoRule:" + edits); }
        @AssertLegal void assertAny() { calls.add("memoAny:" + edits); }
        @Apply Memo edited(EditMemo edit) {
            calls.add("memoApply:" + edits);
            return new Memo(memoId, edits + 10);
        }
        @InterceptApply Object ignoreUnchanged(SetMemo set) {
            calls.add("memoIntercept:" + edits);
            return set.edits() == edits ? null : set;
        }
    }
    record SetMemo(String memoId, int edits) { @Apply Memo apply(Memo memo) { return new Memo(memoId, edits); } }
    @Model(searchable = false)
    record Pin(@EntityId String pinId, int seen) {}
    record PinMemo(String pinId, String memoId) { @Apply Pin apply(Memo memo) { return new Pin(pinId, memo.edits()); } }
    record CreateMemo(String memoId) { @Apply Memo apply() { return new Memo(memoId, 0); } }
    record CreateMemos(List<String> ids) {
        @Apply List<Memo> apply() { return ids.stream().map(id -> new Memo(id, 0)).toList(); }
    }
    record CopyMemo(String source, String copy) {
        @Apply Memo apply(@Association("source") Memo memo, @Association("copy") @Nullable Memo existing) {
            return new Memo(copy, memo.edits());
        }
    }
    record EditMemo(String memoId) { @Apply Memo apply(Memo memo) { return new Memo(memoId, memo.edits() + 1); } }

    @Model(searchable = false)
    record Order(@EntityId String orderId, boolean held, int shipments) {
        @AssertLegal void assertNotHeld() {
            calls.add("orderRule:" + shipments);
            if (held) { throw new IllegalCommandException("Order is held"); }
        }
        @AssertLegal(afterHandler = true) void assertResult() { calls.add("orderAfter:" + shipments); }
    }
    record CreateOrder(String orderId, boolean held) { @Apply Order apply() { return new Order(orderId, held, 0); } }
    record ShipOrder(String orderNumber) {
        @Apply Order apply(@Association("orderNumber") Order order) {
            return new Order(order.orderId(), order.held(), order.shipments() + 1);
        }
    }

    @Model(searchable = false)
    record Tag(@EntityId String tagId, int uses, boolean retired) {
        @AssertLegal void assertUsable(UseTags use) {
            calls.add("tagBefore:" + tagId + ":" + uses);
            if (retired) { throw new IllegalCommandException("Tag is retired"); }
        }
        @AssertLegal(afterHandler = true) void assertResult() {
            calls.add("tagAfter:" + tagId + ":" + uses);
            if (uses > 50) { throw new IllegalCommandException("Tag is used too often"); }
        }
        @Apply Tag created(CreateTags create) {
            calls.add("tagApply:" + tagId);
            return new Tag(tagId, uses + 1, retired);
        }
    }
    record CreateTags(List<String> ids) {
        @Apply List<Tag> apply() { return ids.stream().map(id -> new Tag(id, 0, false)).toList(); }
    }
    record UseTags(List<String> ids, int times) {
        @Apply List<Tag> apply(@Association("ids") List<Graph<Tag>> tags) {
            return tags.stream().map(Graph::get)
                    .map(tag -> new Tag(tag.tagId(), tag.uses() + times, tag.retired())).toList();
        }
    }
    record RetireTag(String tagId) { @Apply Tag apply(Tag tag) { return new Tag(tagId, tag.uses(), true); } }
    record CreateAnyTag(String id) { @Apply Object apply() { return new Tag(id, 0, false); } }

    record Seal(boolean sealed) {
        @AssertLegal void assertOpen() { if (sealed) { throw new IllegalCommandException("Vault is sealed"); } }
    }
    @Model(searchable = false)
    record Vault(@EntityId String vaultId, @AssertLegal Seal seal) {}
    record CreateVault(String vaultId, Seal seal) { @Apply Vault apply() { return new Vault(vaultId, seal); } }
    record OpenVault(String vaultId) { @Apply Vault apply(Vault vault) { return new Vault(vaultId, new Seal(false)); } }

    @Model(searchable = false)
    record Folder(@EntityId String folderId, boolean closed) {
        @AssertLegal(cascade = true)
        void assertOpen() { if (closed) { throw new IllegalCommandException("Folder is closed"); } }
    }
    @Model(searchable = false)
    record Sheet(@EntityId String sheetId, @Parent(Folder.class) String folderId, int touches) {}
    record CreateFolder(String folderId, boolean closed) { @Apply Folder apply() { return new Folder(folderId, closed); } }
    record CloseFolder(String folderId) { @Apply Folder apply(Folder folder) { return new Folder(folderId, true); } }
    record CreateSheet(String sheetId, String folderId) { @Apply Sheet apply() { return new Sheet(sheetId, folderId, 0); } }
    record TouchSheet(String sheetId) {
        @Apply Sheet apply(Sheet sheet) { return new Sheet(sheetId, sheet.folderId(), sheet.touches() + 1); }
    }

    static class PadId extends Id<Pad> {
        PadId(String id) { super(id); }
    }

    @Model(searchable = false)
    record Pad(@EntityId PadId padId, boolean locked, int edits) {
        @AssertLegal(priority = 3)
        void assertUnlocked() {
            calls.add("noArg:" + edits);
            if (locked) { throw new IllegalCommandException("Pad is locked"); }
        }

        @AssertLegal(priority = 2)
        void assertEdit(Edit edit) { calls.add("payload:" + edit.getClass().getSimpleName() + ":" + edits); }

        @AssertLegal(priority = 1, allowedClasses = Edit.class)
        void assertAllowed() { calls.add("allowed:" + edits); }

        @AssertLegal(afterHandler = true)
        void assertResult() {
            calls.add("after:" + edits);
            if (edits > 50) { throw new IllegalCommandException("Too many edits"); }
        }
    }

    record CreatePad(PadId padId, boolean locked) { @Apply Pad apply() { return new Pad(padId, locked, 0); } }
    record EditPad(PadId padId) implements Edit {
        @Apply Pad apply(Pad pad) { return new Pad(padId, pad.locked(), pad.edits() + 1); }
    }
    record TouchPad(PadId padId) {
        @Apply Pad apply(Pad pad) { return new Pad(padId, pad.locked(), pad.edits() + 1); }
    }
    record LockPad(PadId padId, int edits) {
        @Apply Pad apply(Pad pad) { return new Pad(padId, true, edits); }
    }
}
