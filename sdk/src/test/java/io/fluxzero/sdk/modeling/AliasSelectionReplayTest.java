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

import io.fluxzero.common.ConsistentHashing;
import io.fluxzero.common.api.SerializedMessage;
import io.fluxzero.common.api.modeling.GetModelEvents;
import io.fluxzero.common.api.modeling.ModelEventMetadata;
import io.fluxzero.common.api.modeling.ModelEventStreamRequest;
import io.fluxzero.common.api.modeling.ModelReadBoundary;
import io.fluxzero.common.application.SimplePropertySource;
import io.fluxzero.common.serialization.JsonUtils;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.common.Message;
import io.fluxzero.sdk.configuration.DefaultFluxzero;
import io.fluxzero.sdk.persisting.eventsourcing.Apply;
import io.fluxzero.sdk.persisting.eventsourcing.InterceptApply;
import io.fluxzero.sdk.persisting.repository.ModelReadException;
import io.fluxzero.sdk.tracking.handling.Association;
import jakarta.annotation.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.UnaryOperator;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static java.util.stream.Collectors.joining;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.params.provider.Arguments.arguments;

class AliasSelectionReplayTest {
    private static final String EMAIL = "someone@example.com";

    private Fluxzero app = app(false);

    private static Fluxzero app(boolean aliasTargets) {
        return DefaultFluxzero.builder().disableKeepalive().disableShutdownHook()
                .replacePropertySource(ignored -> new SimplePropertySource(
                        Map.of("fluxzero.model.aliasTargets", String.valueOf(aliasTargets))))
                .build(new WithoutOutcomesClient());
    }

    @AfterEach
    void tearDown() { app.close(); }

    @Test
    void aliasLookupsRetainOnlyTheSelectedIdOnce() {
        run(new PutMember("member", EMAIL, 1));
        run(new CountMember("receipt", EMAIL, 20));
        assertEquals(Map.of(CommitAttempt.aliasLookupKey(EMAIL, EMAIL, Member.class), "member"), retained("receipt"));
        assertFalse(retained("receipt").toString().contains("someone"),
                    "The value used for the lookup may be protected and must not reach the event");

        run(new PutMember("member", null, 1));
        run(new PutMember("other", EMAIL, 2));
        assertEquals(20, rebuiltTotal("receipt"));
    }

    @Test
    void lookupsOfModelsWithoutAliasesRetainNothing() {
        run(new PutPlain("plain", 1));
        run(new CountPlain("receipt", "plain"));
        assertNull(retained("receipt"));
        assertEquals(1, rebuiltTotal("receipt"));
    }

    @Test
    void anAliasSelectedByAnApplyOfTheIdentifiedModelIsRetained() {
        run(new PutMember("member", EMAIL, 1));
        run(new CreateScore(new ScoreId("score")));
        run(new PutMember("member", null, 1));
        run(new PutMember("other", EMAIL, 2));
        assertEquals(1, rebuilt("score", Score.class).value());
    }

    @Test
    void aLookupThatFindsNothingBecauseOfAnEarlierChangeStaysEmpty() {
        run(new PutMember("member", EMAIL, 1));
        run(new RemoveAliasAndLook("member", "receipt", EMAIL));
        assertEquals(-1, app.<Integer>apply(fc -> Fluxzero.loadModel("receipt", Total.class).get().value()));
        assertEquals(-1, rebuiltTotal("receipt"));
    }

    @Test
    void anUpdateThatMovesTheAliasItReadsRetainsNoSelection() {
        run(new PutMember("member", EMAIL, 1));
        run(new LookRemoveAliasAndLook("member", "receipt", EMAIL));
        assertNull(retained("receipt"), "Equal lookups with different results cannot be told apart");
        assertEquals(-1, rebuiltTotal("receipt"));
    }

    @Test
    void aLookupByIdRetainsNothing() {
        run(new PutMember("member", EMAIL, 1));
        run(new CountMember("receipt", "member", 1));
        assertNull(retained("receipt"));
        assertEquals(1, rebuiltTotal("receipt"));
    }

    @Test
    void aLookupOfAnotherTypeNeverGetsTheSelectionOfAnEqualAlias() {
        run(new PutProfile("profile", "user"));
        run(new Register("user"));
        assertEquals("false profile", rebuilt("user", User.class).seen());
        run(new PutProfile("profile", null));
        assertEquals("false profile", rebuilt("user", User.class).seen());
    }

    @Test
    void aMissingAliasNeverRetainsTheRequestedValue() {
        run(new CountChildrenOf("receipt", EMAIL));
        assertEquals(Set.of(CommitAttempt.aliasLookupKey(EMAIL, EMAIL, Member.class)), retained("receipt").keySet());
        assertFalse(retained("receipt").toString().contains("someone"));
    }

    @Test
    void everyLookupOfAnUpdateSelectsItsOwnOriginalModel() {
        run(new PutMember("a", "one", 1));
        run(new PutMember("b", "two", 2));
        run(new LookAll("receipt", List.of("one", "two", "free", "a")));
        assertEquals("a1 b2 - a1", rebuilt("receipt", Seen.class).value());

        run(new PutMember("a", "free", 10));
        run(new PutMember("b", "one", 20));
        run(new PutMember("d", "two", 40));
        assertEquals("a1 b2 - a1", rebuilt("receipt", Seen.class).value());
    }

    @Test
    void anIdStillWinsOverAnEqualAliasOfAnotherSelectedModel() {
        run(new PutPerson("old", List.of(), 1));
        run(new PutPerson("new", List.of("mail", "old"), 2));
        run(new LookPersons("receipt", List.of("mail", "old")));
        assertEquals("new2 old1", rebuilt("receipt", Seen.class).value());
    }

    @Test
    void readingOnlyTheIdNeverRebuildsTheSelectedModel() {
        run(new PutPeer("left", "l", null));
        run(new PutPeer("right", "r", null));
        for (int i = 0; i < 20; i++) {
            run(new Meet("left", "r"));
            run(new Meet("right", "l"));
        }
        run(new PutPeer("left", "moved-l", null));
        run(new PutPeer("right", "moved-r", null));
        run(new Meet("left", "moved-r"));
        assertTimeoutPreemptively(Duration.ofSeconds(20), () ->
                assertEquals("right", rebuilt("left", Peer.class).met()));
    }

    @Test
    void theIdOfADocumentOnlyModelStaysAvailableAfterItChanged() {
        run(new PutNote("note", "slug", 1));
        run(new PointAtNote("receipt", "slug"));
        run(new PutNote("note", "slug", 2));
        run(new PutNote("note", "other", 3));
        assertEquals("note", rebuilt("receipt", Seen.class).value());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void anInjectedModelIsRebuiltWithTheModelItsAliasSelected(boolean graph) {
        run(new PutMember("member", EMAIL, 1));
        run(injectMember("receipt", EMAIL, graph));
        assertEquals("member1", rebuilt("receipt", Seen.class).value());
        assertFalse(retained("receipt").toString().contains("someone"));

        run(new PutMember("member", null, 2));
        assertEquals("member1", rebuilt("receipt", Seen.class).value());
        run(new PutMember("other", EMAIL, 3));
        assertEquals("member1", rebuilt("receipt", Seen.class).value());
        run(new PutMember("other", null, 3));
        run(new PutMember(EMAIL, null, 4));
        assertEquals("member1", rebuilt("receipt", Seen.class).value());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void anInjectedModelThatWasMissingStaysMissing(boolean graph) {
        run(new PutMember("member", null, 1));
        run(injectMember("receipt", EMAIL, graph));
        assertEquals("-", rebuilt("receipt", Seen.class).value());
        run(new PutMember("member", EMAIL, 2));
        assertEquals("-", rebuilt("receipt", Seen.class).value());
    }

    /** The first evaluation reads the state in which the Model was deleted, while the alias leads to it again by then. */
    @Test
    void aDeletedModelThatGetsItsAliasBackDuringTheUpdateIsInjected() {
        run(new PutMember("member", EMAIL, 1));
        run(new RemoveMember("member"));
        AtomicReference<Object> meanwhile = new AtomicReference<>(new PutMember("member", EMAIL, 2));
        run(new InterruptedUpdates(List.of(new InjectMember("receipt", EMAIL)), () -> {
            Object update = meanwhile.getAndSet(null);
            if (update != null) { CompletableFuture.runAsync(() -> run(update)).join(); }
        }));
        assertEquals("member2", rebuilt("receipt", Seen.class).value());
    }

    @Test
    void aModelInjectedByItsIdRetainsNothing() {
        run(new PutMember("member", EMAIL, 1));
        run(new InjectMember("receipt", "member"));
        assertNull(retained("receipt"));
        assertEquals("member1", rebuilt("receipt", Seen.class).value());
    }

    @Test
    void everyInjectedModelOfACollectionIsRebuilt() {
        run(new PutMember("a", "one", 1));
        run(new PutMember("b", "two", 2));
        run(new PutMember("c", null, 3));
        run(new InjectMembers("receipt", List.of("one", "c", "two")));
        run(new PutMember("b", null, 20));
        run(new PutMember("a", "two", 10));
        assertEquals("a1 c3 b2", rebuilt("receipt", Seen.class).value());
    }

    @Test
    void anInjectedModelOfALaterPhaseIsRebuilt() {
        run(new PutMember("member", EMAIL, 1));
        run(new CreateThenDescribe("receipt", EMAIL));
        assertEquals("member1", rebuilt("receipt", Described.class).value());
        run(new PutMember("member", null, 2));
        run(new PutMember("other", EMAIL, 3));
        assertEquals("member1", rebuilt("receipt", Described.class).value());
    }

    @Test
    void anEventWithoutARetainedSelectionFollowsTheAlias() {
        run(new PutMember("member", EMAIL, 1));
        run(new InjectMember("receipt", EMAIL));
        forgetSelections("receipt");
        assertEquals("member1", rebuilt("receipt", Seen.class).value());
    }

    @Test
    void aModelThatIsOnlyInjectedByItsIdStaysMissingOnceTheIdIsAnAlias() {
        app.close();
        app = app(true);
        run(new PutMember("member", EMAIL, 1));
        run(new InjectMember("receipt", EMAIL));
        assertEquals("-", app.apply(fc -> Fluxzero.loadModel("receipt", Seen.class).get().value()));
        assertEquals("-", rebuilt("receipt", Seen.class).value());

        run(new InjectMember("later", "free"));
        run(new PutMember("member", "free", 2));
        assertEquals("-", rebuilt("later", Seen.class).value());

        forgetSelections("later");
        assertThrows(ModelReadException.class, () -> rebuilt("later", Seen.class));
    }

    @Test
    void aLookupDoesNotDecideWhichModelIsInjected() {
        String id = sameKey(candidate -> CommitAttempt.aliasLookupKey(candidate, candidate, Object.class),
                            CommitAttempt.aliasLookupKey(EMAIL, EMAIL, Member.class));
        run(new PutMember("member", EMAIL, 1));
        run(new PutPlain(id, 7));
        run(new LookUpAndInject("receipt", EMAIL, id));
        assertEquals("member1 7", rebuilt("receipt", Seen.class).value());
    }

    @Test
    void idsWithTheSameKeyAreResolvedSeparately() {
        run(new PutMember("member", EMAIL, 1));
        run(new InjectMember("probe", EMAIL));
        String key = retained("probe").keySet().iterator().next();
        String id = sameKey(candidate -> "$alias:param:" + ConsistentHashing.computeSegment(candidate, 1 << 16), key);
        run(new PutMember(id, null, 2));
        run(new InjectMembers("receipt", List.of(EMAIL, id)));
        assertNull(retained("receipt"));
        assertEquals("member1 " + id + "2", rebuilt("receipt", Seen.class).value());
    }

    @Test
    void aModelThatGetsItsAliasInAnEarlierPhaseStaysSelected() {
        run(new PutMember("member", null, 1));
        run(new GiveAliasThenDescribe("receipt", "member", EMAIL));
        assertEquals("member1", app.apply(fc -> Fluxzero.loadModel("receipt", Described.class).get().value()));
        assertEquals("member1", rebuilt("receipt", Described.class).value());
        run(new PutMember("member", null, 2));
        run(new PutMember("other", EMAIL, 3));
        assertEquals("member1", rebuilt("receipt", Described.class).value());
    }

    @Test
    void aModelThatIsDeletedInAnEarlierPhaseStaysMissing() {
        run(new PutGroup("group"));
        run(new PutChild("child", "nick", "group"));
        run(new DeleteChildrenThenDescribe("receipt", "group", "nick"));
        assertEquals("-", app.apply(fc -> Fluxzero.loadModel("receipt", Described.class).get().value()));
        assertEquals("-", rebuilt("receipt", Described.class).value());
    }

    @Test
    void aCheckInsideAnApplyDoesNotDecideWhichModelIsInjected() {
        run(new PutMember("member", EMAIL, 1));
        run(new PutMember("other", null, 2));
        run(new CheckThenInject("receipt", EMAIL));
        assertEquals(Set.of("member"), Set.copyOf(retained("receipt").values()));
        run(new PutMember("member", null, 3));
        run(new PutMember("other", EMAIL, 4));
        assertEquals("member1", rebuilt("receipt", Seen.class).value());
    }

    @Test
    void aMissingModelOfAnInterfaceStaysMissing() {
        run(new PutDog("dog", null));
        run(new InjectAnimal("receipt", "rex"));
        run(new PutDog("dog", "rex"));
        assertEquals("-", rebuilt("receipt", Seen.class).value());
    }

    @Test
    void anAliasAndAnIdOfTheSameModelAreRebuilt() {
        run(new PutMember("a", EMAIL, 1));
        run(new PutMember("b", null, 2));
        run(new InjectMembers("receipt", List.of(EMAIL, "b")));
        run(new PutMember("a", null, 3));
        run(new PutMember("b", EMAIL, 4));
        assertEquals("a1 b2", rebuilt("receipt", Seen.class).value());

        forgetSelections("receipt");
        assertEquals("b2 b2", rebuilt("receipt", Seen.class).value());
    }

    static Stream<Arguments> updatesWithAnIdAndAnAliasOfOneModel() {
        Object injectByAlias = new InjectMember("receipt", EMAIL);
        return Stream.of(
                arguments(new Updates(List.of(new PutMember("member", EMAIL, 2), injectByAlias)), "member2"),
                arguments(new Updates(List.of(injectByAlias, new PutMember("member", EMAIL, 2))), "member1"),
                arguments(new Updates(List.of(new PutMember("member", null, 2), injectByAlias)), "-"),
                arguments(new Updates(List.of(new InjectMember("other", "member"), injectByAlias)), "member1"),
                arguments(new Updates(List.of(injectByAlias, new InjectMemberGraph("other", "member"))), "member1"),
                arguments(new InjectMembers("receipt", List.of("member", EMAIL)), "member1 member1"),
                arguments(new Updates(List.of(new InjectMember("other", EMAIL),
                                              new InjectMembers("receipt", List.of(EMAIL, "member")))), "member1 member1"),
                arguments(afterMovingTheAlias(new InjectBoth("receipt", "member", EMAIL, List.of())), "member2 next7"),
                arguments(afterMovingTheAlias(new InjectBoth("receipt", EMAIL, "member", List.of())), "next7 member2"),
                arguments(afterMovingTheAlias(new InjectBoth("receipt", "member", "none", List.of(EMAIL, "member"))),
                          "member2 - next7 member2"),
                arguments(new Updates(List.of(new PutMember("member", null, 2),
                                              new InjectBoth("receipt", "member", EMAIL, List.of("member", EMAIL)))),
                          "member2 - member2 -"),
                arguments(new Updates(List.of(new RemoveMember("member"),
                                              new InjectMembers("receipt", List.of("member", EMAIL)))), "- -"),
                arguments(afterMovingTheAlias(new AddMember("member", EMAIL), new InjectMember("receipt", "member")),
                          "member9"));
    }

    private static Object afterMovingTheAlias(Object... updates) {
        return new Updates(Stream.concat(Stream.of(new PutMember("member", null, 2), new PutMember("next", EMAIL, 7)),
                                         Stream.of(updates)).toList());
    }

    @ParameterizedTest
    @MethodSource("updatesWithAnIdAndAnAliasOfOneModel")
    void anUpdateCanUseAnIdAndAnAliasOfOneModel(Object update, String expected) {
        for (boolean cached : List.of(true, false)) {
            run(new PutMember("member", EMAIL, 1));
            if (!cached) { app.cache().clear(); }
            run(update);
            assertEquals(expected, app.apply(fc -> Fluxzero.loadModel("receipt", Seen.class).get().value()));
            assertEquals(expected, rebuilt("receipt", Seen.class).value());
            tearDown();
            app = app(false);
        }
    }

    private static String sameKey(UnaryOperator<String> key, String expected) {
        return IntStream.range(0, 10_000_000).mapToObj(i -> "p" + i)
                .filter(candidate -> key.apply(candidate).equals(expected)).findFirst().orElseThrow();
    }

    private void forgetSelections(String id) {
        var event = lastEvent(id);
        event.setMetadata(event.getMetadata().without(ModelEventMetadata.ALIAS_BINDINGS));
        assertNull(retained(id));
    }

    private static Object injectMember(String seenId, String who, boolean graph) {
        return graph ? new InjectMemberGraph(seenId, who) : new InjectMember(seenId, who);
    }

    private void run(Object update) {
        app.apply(fc -> fc.executeModelCommit(Message.asMessage(update)).join());
    }

    private int rebuiltTotal(String id) { return rebuilt(id, Total.class).value(); }

    private <T> T rebuilt(String id, Class<T> type) {
        app.cache().clear();
        return app.apply(fc -> Fluxzero.loadModel(id, type).get());
    }

    private SerializedMessage lastEvent(String id) {
        return app.client().getEventStoreClient().getModelEvents(new GetModelEvents(
                List.of(new ModelEventStreamRequest(id, -1, 10)), ModelReadBoundary.current(), 0))
                .getPayloads().getLast().getEvent();
    }

    private Map<String, String> retained(String id) {
        String encoded = lastEvent(id).getMetadata().get(ModelEventMetadata.ALIAS_BINDINGS);
        return encoded == null ? null : JsonUtils.fromJson(encoded, types ->
                types.constructMapType(Map.class, String.class, String.class));
    }

    @Model(searchable = false) record Member(@EntityId String memberId, @Alias String email, int value) {}
    @Model(searchable = false) record Plain(@EntityId String plainId, int value) {}
    @Model(searchable = false) record Score(@EntityId ScoreId scoreId, int value) {
        @Apply static Score create(CreateScore update) {
            return new Score(update.scoreId(), Fluxzero.loadModel(EMAIL, Member.class).get().value());
        }
    }
    static final class ScoreId extends Id<Score> { ScoreId(String id) { super(id); } }
    @Model(searchable = false) record Total(@EntityId String totalId, int value) {
        @Apply Total look(LookRemoveAliasAndLook update) {
            Member found = Fluxzero.loadModel(update.email(), Member.class).get();
            return new Total(totalId, found == null ? -1 : found.value());
        }
        @Apply Total look(RemoveAliasAndLook update) {
            Member found = Fluxzero.loadModel(update.email(), Member.class).get();
            return new Total(totalId, found == null ? -1 : found.value());
        }
    }

    @Model(searchable = false) record Person(@EntityId String personId, @Alias List<String> aliases, int value) {}
    @Model(searchable = false) record Peer(@EntityId String peerId, @Alias String email, String met) {}
    @Model(persistence = ModelPersistence.DOCUMENT) record DocumentNote(@EntityId String noteId, @Alias String slug, int value) {}
    @Model(searchable = false) record Seen(@EntityId String seenId, String value) {}

    @Model(searchable = false) record Described(@EntityId String describedId, String value) {
        @Apply Described describe(CreateThenDescribe update, @Association("who") Member member) {
            return new Described(describedId, describeMember(member));
        }
        @Apply Described describe(GiveAliasThenDescribe update, @Nullable @Association("who") Member member) {
            return new Described(describedId, member == null ? "-" : member.memberId() + "1");
        }
        @Apply Described describe(DeleteChildrenThenDescribe update, @Nullable @Association("who") Child child) {
            return new Described(describedId, child == null ? "-" : child.childId());
        }
    }

    @Model(searchable = false) interface Animal { @EntityId String animalId(); }
    @Model(searchable = false) record Dog(@EntityId String animalId, @Alias String name) implements Animal {}

    record PutDog(String animalId, String name) {
        @Apply Dog apply(@Nullable Dog before) { return new Dog(animalId, name); }
    }

    record InjectAnimal(String seenId, String who) {
        @Apply Seen apply(@Nullable @Association("who") Animal animal) {
            return new Seen(seenId, animal == null ? "-" : animal.animalId());
        }
    }

    record GiveAliasThenDescribe(String describedId, String memberId, String who) {
        @Apply Member give(@Association("memberId") Member before) {
            return new Member(memberId, who, before.value());
        }
        @Apply Described create() { return new Described(describedId, "created"); }
    }

    @Model(searchable = false) record Group(@EntityId String groupId) {}
    @Model(searchable = false) record Child(@EntityId String childId, @Alias String nick,
                                            @Parent(Group.class) String groupId) {}

    record PutGroup(String groupId) {
        @Apply Group create() { return new Group(groupId); }
    }

    record PutChild(String childId, String nick, String groupId) {
        @Apply Child create() { return new Child(childId, nick, groupId); }
    }

    record DeleteChildrenThenDescribe(String describedId, String groupId, String who) {
        @Apply List<Graph<Child>> delete(Graph<Group> group) {
            return group.children(Child.class).stream().map(Graph::delete).toList();
        }
        @Apply Described create() { return new Described(describedId, "created"); }
    }

    record Updates(List<Object> updates) {
        @InterceptApply List<Object> split() { return updates; }
    }

    record InterruptedUpdates(List<Object> updates, Runnable interruption) {
        @InterceptApply List<Object> split() {
            interruption.run();
            return updates;
        }
    }

    record CheckThenInject(String seenId, String who) {
        @Apply Seen apply(@Association("who") Member member) {
            if (!Graph.isLoading()) {
                Fluxzero.assertLegal(new Updates(List.of(
                        new PutMember("member", null, 5), new PutMember("other", who, 6), new InjectMember("check", who))));
            }
            return new Seen(seenId, describeMember(member));
        }
    }

    private static String describeMember(Member member) {
        return member == null ? "-" : member.memberId() + member.value();
    }

    record CreateThenDescribe(String describedId, String who) {
        @Apply Described create() { return new Described(describedId, "created"); }
    }

    record InjectMember(String seenId, String who) {
        @Apply Seen apply(@Nullable @Association("who") Member member) {
            return new Seen(seenId, describeMember(member));
        }
    }

    record InjectMemberGraph(String seenId, String who) {
        @Apply Seen apply(@Association("who") Graph<Member> member) {
            return new Seen(seenId, describeMember(member.get()));
        }
    }

    record LookUpAndInject(String seenId, String who, String plainId) {
        @Apply Seen apply(Plain plain) {
            return new Seen(seenId, describeMember(Fluxzero.loadModel(who, Member.class).get()) + " " + plain.value());
        }
    }

    record InjectMembers(String seenId, List<String> who) {
        @Apply Seen apply(@Association("who") List<Graph<Member>> members) {
            return new Seen(seenId, members.stream().map(member -> describeMember(member.get())).collect(joining(" ")));
        }
    }

    record InjectBoth(String seenId, String first, String second, List<String> others) {
        @Apply Seen apply(@Nullable @Association("first") Member first, @Nullable @Association("second") Member second,
                          @Association("others") List<Graph<Member>> others) {
            return new Seen(seenId, Stream.concat(Stream.of(describeMember(first), describeMember(second)),
                                                  others.stream().map(member -> describeMember(member.get())))
                    .collect(joining(" ")));
        }
    }

    record AddMember(String memberId, String other) {
        @Apply Member apply(Member member, @Association("other") Member other) {
            return new Member(memberId, member.email(), member.value() + other.value());
        }
    }

    record RemoveMember(String memberId) {
        @Apply Member apply(Member member) { return null; }
    }

    record PutPerson(String personId, List<String> aliases, int value) {
        @Apply Person apply() { return new Person(personId, aliases, value); }
    }

    record PutPeer(String peerId, String email, String met) {
        @Apply Peer apply(@Nullable Peer before) { return new Peer(peerId, email, met); }
    }

    record Meet(String peerId, String email) {
        @Apply Peer apply(Peer before) {
            return new Peer(peerId, before.email(), Fluxzero.loadGraph(email, Peer.class).id().toString());
        }
    }

    record PutNote(String noteId, String slug, int value) {
        @Apply DocumentNote apply(@Nullable DocumentNote before) { return new DocumentNote(noteId, slug, value); }
    }

    record PointAtNote(String seenId, String slug) {
        @Apply Seen apply() { return new Seen(seenId, Fluxzero.loadGraph(slug, DocumentNote.class).id().toString()); }
    }

    record LookPersons(String seenId, List<String> lookups) {
        @Apply Seen apply() {
            return new Seen(seenId, lookups.stream().map(lookup -> Fluxzero.loadModel(lookup, Person.class).get())
                    .map(found -> found.personId() + found.value()).collect(joining(" ")));
        }
    }

    record LookAll(String seenId, List<String> lookups) {
        @Apply Seen apply() {
            return new Seen(seenId, lookups.stream().map(lookup -> Fluxzero.loadModel(lookup, Member.class).get())
                    .map(found -> found == null ? "-" : found.memberId() + found.value()).collect(joining(" ")));
        }
    }

    @Model(searchable = false) record Profile(@EntityId String profileId, @Alias String userId) {}
    @Model(searchable = false) record User(@EntityId String userId, String seen) {}

    record PutProfile(String profileId, String userId) {
        @Apply Profile apply(@Nullable Profile before) { return new Profile(profileId, userId); }
    }

    record Register(String userId) {
        @Apply User create() {
            boolean known = Fluxzero.loadGraph(userId, User.class).isPresent();
            return new User(userId, known + " " + Fluxzero.loadModel(userId, Profile.class).get().profileId());
        }
    }

    record CreateScore(ScoreId scoreId) {}

    record RemoveAliasAndLook(String memberId, String totalId, String email) {
        @Apply Member remove(Member before) { return new Member(memberId, null, before.value()); }
        @Apply Total create() { return new Total(totalId, 0); }
    }

    record LookRemoveAliasAndLook(String memberId, String totalId, String email) {
        @Apply Member remove(Member before) {
            return new Member(memberId, null, Fluxzero.loadModel(email, Member.class).get().value());
        }
        @Apply Total create() { return new Total(totalId, 0); }
    }

    record CountChildrenOf(String totalId, String email) {
        @Apply Total apply() {
            return new Total(totalId, Fluxzero.loadGraph(email, Member.class).filterBranches(child -> true).children().size());
        }
    }

    record PutMember(String memberId, String email, int value) {
        @Apply Member apply(@Nullable Member before) { return new Member(memberId, email, value); }
    }

    record PutPlain(String plainId, int value) {
        @Apply Plain apply(@Nullable Plain before) { return new Plain(plainId, value); }
    }

    record CountMember(String totalId, String email, int times) {
        @Apply Total apply() {
            int total = 0;
            for (int i = 0; i < times; i++) { total += Fluxzero.loadModel(email, Member.class).get().value(); }
            return new Total(totalId, total);
        }
    }

    record CountPlain(String totalId, String selected) {
        @Apply Total apply() { return new Total(totalId, Fluxzero.loadModel(selected, Plain.class).get().value()); }
    }
}
