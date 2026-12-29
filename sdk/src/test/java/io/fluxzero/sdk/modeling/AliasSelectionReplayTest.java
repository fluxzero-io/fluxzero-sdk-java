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
import io.fluxzero.sdk.tracking.handling.Association;
import jakarta.annotation.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

import static java.util.stream.Collectors.joining;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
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
    void aLookupOfAnotherTypeNeverGetsTheSelectionOfAnEqualAlias() {
        run(new PutProfile("profile", "user"));
        run(new Register("user"));
        assertEquals("false profile", rebuilt("user", User.class).seen());
        run(new PutProfile("profile", null));
        assertEquals("false profile", rebuilt("user", User.class).seen());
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
    void aModelInjectedByItsIdRetainsNothing() {
        run(new PutMember("member", EMAIL, 1));
        run(new InjectMember("receipt", "member"));
        assertNull(retained("receipt"));
        assertEquals("member1", rebuilt("receipt", Seen.class).value());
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
    void aModelThatGetsItsAliasInAnEarlierPhaseStaysSelected() {
        run(new PutMember("member", null, 1));
        run(new GiveAliasThenDescribe("receipt", "member", EMAIL));
        assertEquals("member1", app.apply(fc -> Fluxzero.loadModel("receipt", Described.class).get().value()));
        assertEquals("member1", rebuilt("receipt", Described.class).value());
        run(new PutMember("member", null, 2));
        run(new PutMember("other", EMAIL, 3));
        assertEquals("member1", rebuilt("receipt", Described.class).value());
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

    private void forgetSelections(String id) {
        var event = lastEvent(id);
        event.setMetadata(event.getMetadata().without(ModelEventMetadata.ALIAS_BINDINGS));
        assertNull(retained(id));
    }

    private void run(Object update) {
        app.apply(fc -> fc.executeModelCommit(Message.asMessage(update)).join());
    }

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

    @Model(searchable = false) record Peer(@EntityId String peerId, @Alias String email, String met) {}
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

    record GiveAliasThenDescribe(String describedId, String memberId, String who) {
        @Apply Member give(@Association("memberId") Member before) {
            return new Member(memberId, who, before.value());
        }
        @Apply Described create() { return new Described(describedId, "created"); }
    }

    @Model(searchable = false) record Group(@EntityId String groupId) {}
    @Model(searchable = false) record Child(@EntityId String childId, @Alias String nick,
                                            @Parent(Group.class) String groupId) {}

    record DeleteChildrenThenDescribe(String describedId, String groupId, String who) {
        @Apply List<Graph<Child>> delete(Graph<Group> group) {
            return group.children(Child.class).stream().map(Graph::delete).toList();
        }
        @Apply Described create() { return new Described(describedId, "created"); }
    }

    record Updates(List<Object> updates) {
        @InterceptApply List<Object> split() { return updates; }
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

    record PutPeer(String peerId, String email, String met) {
        @Apply Peer apply(@Nullable Peer before) { return new Peer(peerId, email, met); }
    }

    record Meet(String peerId, String email) {
        @Apply Peer apply(Peer before) {
            return new Peer(peerId, before.email(), Fluxzero.loadGraph(email, Peer.class).id().toString());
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

    record PutMember(String memberId, String email, int value) {
        @Apply Member apply(@Nullable Member before) { return new Member(memberId, email, value); }
    }

    record InterruptedUpdates(List<Object> updates, Runnable interruption) {
        @InterceptApply List<Object> split() {
            interruption.run();
            return updates;
        }
    }
}
