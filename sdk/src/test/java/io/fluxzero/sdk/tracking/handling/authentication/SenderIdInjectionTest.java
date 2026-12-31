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

package io.fluxzero.sdk.tracking.handling.authentication;

import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.configuration.ApplicationProperties;
import io.fluxzero.sdk.configuration.DefaultFluxzero;
import io.fluxzero.sdk.modeling.Aggregate;
import io.fluxzero.sdk.modeling.AssertLegal;
import io.fluxzero.sdk.modeling.EntityId;
import io.fluxzero.sdk.modeling.Id;
import io.fluxzero.sdk.modeling.Model;
import io.fluxzero.sdk.persisting.eventsourcing.Apply;
import io.fluxzero.sdk.persisting.eventsourcing.InterceptApply;
import io.fluxzero.sdk.test.TestFixture;
import io.fluxzero.sdk.tracking.handling.HandleCommand;
import io.fluxzero.sdk.tracking.handling.HandleEvent;
import io.fluxzero.sdk.tracking.handling.HandleQuery;
import io.fluxzero.sdk.web.HandleGet;
import io.fluxzero.sdk.web.PathParam;
import lombok.With;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;

import static io.fluxzero.sdk.tracking.handling.authentication.AbstractUserProvider.DEFAULT_USER_KEY;
import static io.fluxzero.sdk.tracking.handling.authentication.AbstractUserProvider.USE_USER_ID_METADATA_PROPERTY;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Covers {@code @SenderId} injection next to full-user injection, in particular during replay. */
class SenderIdInjectionTest {
    private final ProjectId projectId = new ProjectId("p1");
    private final Sender alice = new Sender(new UserId("alice"));
    private final Sender bob = new Sender(new UserId("bob"));
    private final List<Object> lookups = new CopyOnWriteArrayList<>();
    private volatile boolean noSystemUser;
    private final List<Object> handledSenderIds = new CopyOnWriteArrayList<>();
    private final List<Object> handledIdPayloads = new CopyOnWriteArrayList<>();
    private final Set<String> deleted = new java.util.concurrent.CopyOnWriteArraySet<>();

    private TestFixture fixture(boolean async, boolean idMetadata) {
        return fixture(async, idMetadata, null, null);
    }

    private TestFixture fixture(boolean async, boolean idMetadata, String property, Boolean value) {
        var builder = DefaultFluxzero.builder()
                .addPropertySource(name -> value != null && name.equals(property) ? value.toString() : null).registerUserProvider(new AbstractUserProvider(Sender.class) {
            @Override
            public User getUserById(Object id) {
                if (id instanceof Sender sender) {
                    return sender;
                }
                lookups.add(id);
                return deleted.contains(id.toString()) ? null : new Sender(new UserId(id.toString()));
            }

            @Override
            public User getSystemUser() { return noSystemUser ? null : new Sender(new UserId("system")); }

            @Override
            protected boolean isSystemUser(User user) { return "system".equals(user.id()); }
        });
        return (async ? TestFixture.createAsync(builder) : TestFixture.create(builder))
                .withProperty(USE_USER_ID_METADATA_PROPERTY, idMetadata).registerHandlers(new Handler());
    }

    @ParameterizedTest
    @CsvSource({"false,false", "false,true", "true,false", "true,true"})
    void senderIdIsInjectedLiveAndDuringReplay(boolean async, boolean idMetadata) {
        fixture(async, idMetadata)
                .givenCommandsByUser(alice, new CreateProject(projectId, new UserId("reviewer")))
                .whenApplying(fc -> {
                    lookups.clear();
                    Project replayed = bob.apply(() -> Fluxzero.loadModel(projectId).get());
                    String storedUser = fc.eventStore().getEvents(projectId).findFirst().orElseThrow()
                            .getMetadata().get(DEFAULT_USER_KEY);
                    return new Observation(replayed, storedUser, new ArrayList<>(lookups));
                })
                .expectThat(fc -> {})
                .expectResult(o -> {
                    // payload ID and sender ID are not confused; replay yields the original sender for both styles
                    assertEquals(new Project(projectId, alice.userId(), alice.userId(), "alice",
                                             new UserId("reviewer")), o.project());
                    if (idMetadata) {
                        assertEquals("alice", o.storedUser());
                        // the Sender parameter was looked up, so the result was stored: replay needs no lookup
                        assertEquals(List.of(), o.replayLookups());
                    } else {
                        assertTrue(o.storedUser().startsWith("{"), o.storedUser());
                        assertEquals(List.of(), o.replayLookups());
                    }
                    return true;
                });
    }

    @ParameterizedTest
    @CsvSource({"false", "true"})
    void senderIdSurvivesUnresolvableUserDuringReplay(boolean async) {
        NoteId noteId = new NoteId("n3");
        fixture(async, true)
                .givenCommandsByUser(alice, new CreateNote(noteId))
                .whenApplying(fc -> {
                    deleted.add("alice");
                    return bob.apply(() -> Fluxzero.loadModel(noteId).get());
                })
                // the stored ID is used as is: neither a user lookup nor the replaying user is involved
                .expectResult(new Note(noteId, alice.userId()));
    }

    @ParameterizedTest
    @CsvSource({"false,false", "false,true", "true,false", "true,true"})
    void senderIdInHandlersAndLegalChecks(boolean async, boolean idMetadata) {
        fixture(async, idMetadata)
                .givenCommandsByUser(alice, new CreateProject(projectId, new UserId("reviewer")))
                .whenCommandByUser(bob, new RenameProject(projectId))
                .expectExceptionalResult(UnauthorizedException.class);
        fixture(async, idMetadata).whenQueryByUser(bob, new WhoAmI()).expectResult(bob.userId());
        // a tagged ID that is itself the payload stays the payload
        fixture(async, idMetadata).whenQueryByUser(bob, new UserId("carol")).expectResult("carol");
        fixture(async, idMetadata).whenQuery(new WhoAmI()).expectResult(new UserId("system"));
    }

    @ParameterizedTest
    @CsvSource({"false", "true"})
    void replayNeedsOnlyTheStoredIdWhenNoUserParameterIsDeclared(boolean async) {
        NoteId noteId = new NoteId("n1");
        fixture(async, true)
                .givenCommandsByUser(alice, new CreateNote(noteId))
                .whenApplying(fc -> {
                    lookups.clear();
                    deleted.add("alice");
                    Note replayed = bob.apply(() -> Fluxzero.loadModel(noteId).get());
                    String storedUser = fc.eventStore().getEvents(noteId).findFirst().orElseThrow()
                            .getMetadata().get(DEFAULT_USER_KEY);
                    return List.of(replayed, storedUser, new ArrayList<>(lookups));
                })
                // the event holds only the ID and replay never asks the provider for the user
                .expectResult(List.of(new Note(noteId, alice.userId()), "alice", List.of()));
    }

    @ParameterizedTest
    @CsvSource({"false,false", "false,true", "true,false", "true,true"})
    void replayOfEventWithoutUserYieldsNullInsteadOfReplayingUser(boolean async, boolean idMetadata) {
        NoteId noteId = new NoteId("n2");
        noSystemUser = true;
        fixture(async, idMetadata)
                .givenAppliedEvents(noteId, new CreateNote(noteId))
                .whenApplying(fc -> {
                    boolean storedUser = fc.eventStore().getEvents(noteId).findFirst().orElseThrow()
                            .getMetadata().containsKey(DEFAULT_USER_KEY);
                    Note replayed = bob.apply(() -> Fluxzero.loadModel(noteId).get());
                    return java.util.Arrays.asList(storedUser, replayed);
                })
                .expectResult(java.util.Arrays.asList(false, new Note(noteId, null)));
    }

    @ParameterizedTest
    @CsvSource({"false,", "true,", "false,true", "true,true", "false,false", "true,false"})
    void aggregateReplayNeverFallsBackForSenderId(boolean async, Boolean property) {
        noSystemUser = true;
        fixture(async, true, ApplicationProperties.AGGREGATE_REPLAY_ACTIVE_USER_FALLBACK_PROPERTY, property)
                .givenAppliedEvents("legacy-2", LegacyDraft.class, new CreateLegacyDraftById())
                .whenApplying(fc -> bob.apply(() -> Fluxzero.loadAggregate("legacy-2", LegacyDraft.class).get()))
                .expectResult(new LegacyDraft("no sender"));
    }

    @ParameterizedTest
    @CsvSource({"false,false", "false,true", "true,false", "true,true"})
    void senderIdInInterceptApply(boolean async, boolean idMetadata) {
        fixture(async, idMetadata)
                .givenCommandsByUser(alice, new CreateProject(projectId, new UserId("reviewer")))
                .whenCommandByUser(bob, new ClaimReview(projectId))
                .expectEvents(new AssignReviewer(projectId, bob.userId()))
                .expectThat(fc -> assertEquals(bob.userId(), Fluxzero.loadModel(projectId).get().reviewer()));
    }

    @ParameterizedTest
    @CsvSource({"false,false", "false,true", "true,false", "true,true"})
    void eventHandlerReceivesSenderIdOfTheEvent(boolean async, boolean idMetadata) {
        fixture(async, idMetadata)
                .whenCommandByUser(alice, new CreateNote(new NoteId("n4")))
                .expectThat(fc -> assertEquals(List.of(alice.userId()), handledSenderIds))
                // a handler whose payload parameter is the tagged ID does not start receiving other payloads
                .expectThat(fc -> assertEquals(List.of(), handledIdPayloads));
    }

    @ParameterizedTest
    @CsvSource({"false", "true"})
    void annotatedWebParameterOfTaggedTypeKeepsItsOwnValue(boolean async) {
        fixture(async, true).whenGetByUser(bob, "/users/carol").expectResult("carol for bob");
    }

    record Observation(Project project, String storedUser, List<Object> replayLookups) {
    }

    class Handler {
        @HandleCommand
        void handleIdPayload(UserId payload) {
            handledIdPayloads.add(payload);
        }

        @HandleGet("/users/{userId}")
        String get(@PathParam("userId") UserId userId, UserId senderId) {
            return userId + " for " + senderId;
        }

        @HandleEvent
        void handle(CreateNote event, @jakarta.annotation.Nullable UserId senderId) {
            handledSenderIds.add(senderId);
        }

        @HandleQuery
        String handle(UserId payload) {
            return payload.getFunctionalId();
        }

        @HandleQuery
        UserId handle(WhoAmI query, @SenderId UserId senderId) {
            return senderId;
        }
    }

    @Model(searchable = false, cached = false)
    @With
    public record Project(@EntityId ProjectId projectId, UserId ownerViaSender, UserId ownerViaId, String ownerViaString,
                          UserId reviewer) {
    }

    public record CreateProject(ProjectId projectId, UserId reviewer) {
        @Apply
        Project apply(Sender sender, UserId senderId, @SenderId String rawSenderId) {
            return new Project(projectId, sender.userId(), senderId, rawSenderId, reviewer);
        }
    }

    public record RenameProject(ProjectId projectId) {
        @AssertLegal
        void assertOwner(Project project, UserId senderId) {
            if (!project.ownerViaId().equals(senderId)) {
                throw new UnauthorizedException("Not allowed to rename project");
            }
        }

        @Apply
        Project apply(Project project) {
            return project;
        }
    }

    public record ClaimReview(ProjectId projectId) {
        @InterceptApply
        AssignReviewer intercept(UserId senderId) {
            return new AssignReviewer(projectId, senderId);
        }
    }

    public record AssignReviewer(ProjectId projectId, UserId reviewer) {
        @Apply
        Project apply(Project project) {
            return project.withReviewer(reviewer);
        }
    }

    @Model(searchable = false, cached = false)
    public record Note(@EntityId NoteId noteId, UserId author) {
    }

    public record CreateNote(NoteId noteId) {
        @Apply
        Note apply(UserId senderId) {
            return new Note(noteId, senderId);
        }
    }

    public static class NoteId extends Id<Note> {
        public NoteId(String value) { super(value); }
    }

    @Aggregate(searchable = false, cached = false)
    public record LegacyDraft(String sender) {
    }

    public record CreateLegacyDraftById() {
        @Apply
        LegacyDraft apply(@jakarta.annotation.Nullable UserId senderId) {
            return new LegacyDraft(senderId == null ? "no sender" : senderId.getFunctionalId());
        }
    }

    public record WhoAmI() {
    }

    public record Sender(UserId userId) implements User {
        @Override
        public String id() { return userId.getFunctionalId(); }

        @Override
        public boolean hasRole(String role) { return false; }
    }

    public static class ProjectId extends Id<Project> {
        public ProjectId(String value) { super(value); }
    }

    @SenderId
    public static class UserId extends Id<Sender> {
        public UserId(String value) { super(value); }
    }
}
