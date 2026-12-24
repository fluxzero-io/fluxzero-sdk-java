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

import io.fluxzero.common.api.modeling.GetModelEvents;
import io.fluxzero.common.api.modeling.ModelEventMetadata;
import io.fluxzero.common.api.modeling.ModelEventStreamRequest;
import io.fluxzero.common.api.modeling.ModelReadBoundary;
import io.fluxzero.common.serialization.JsonUtils;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.common.Message;
import io.fluxzero.sdk.configuration.DefaultFluxzero;
import io.fluxzero.sdk.configuration.client.LocalClient;
import io.fluxzero.sdk.persisting.eventsourcing.Apply;
import jakarta.annotation.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static java.util.stream.Collectors.joining;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

class AliasSelectionReplayTest {
    private static final String EMAIL = "someone@example.com";

    private final Fluxzero app = DefaultFluxzero.builder().disableKeepalive().disableShutdownHook()
            .build(LocalClient.newInstance());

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

    private void run(Object update) {
        app.apply(fc -> fc.executeModelCommit(Message.asMessage(update)).join());
    }

    private int rebuiltTotal(String id) { return rebuilt(id, Total.class).value(); }

    private <T> T rebuilt(String id, Class<T> type) {
        app.cache().clear();
        return app.apply(fc -> Fluxzero.loadModel(id, type).get());
    }

    private Map<String, String> retained(String id) {
        String encoded = app.client().getEventStoreClient().getModelEvents(new GetModelEvents(
                List.of(new ModelEventStreamRequest(id, -1, 10)), ModelReadBoundary.current(), 0))
                .getPayloads().getLast().getEvent().getMetadata().get(ModelEventMetadata.ALIAS_BINDINGS);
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
