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

import io.fluxzero.common.api.Metadata;
import io.fluxzero.common.api.modeling.ModelEventMetadata;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.common.MessageType;
import io.fluxzero.sdk.common.Message;
import io.fluxzero.sdk.common.serialization.DeserializingMessage;
import io.fluxzero.sdk.common.serialization.jackson.JacksonSerializer;
import io.fluxzero.sdk.modeling.DefaultEntityHelper;
import io.fluxzero.sdk.modeling.ImmutableAggregateRoot;
import io.fluxzero.sdk.modeling.ImmutableRoot;
import io.fluxzero.sdk.configuration.ApplicationProperties;
import io.fluxzero.sdk.configuration.DefaultFluxzero;
import io.fluxzero.sdk.configuration.FluxzeroBuilder;
import io.fluxzero.sdk.modeling.Aggregate;
import io.fluxzero.sdk.modeling.EntityId;
import io.fluxzero.sdk.modeling.Id;
import io.fluxzero.sdk.modeling.Model;
import io.fluxzero.sdk.modeling.WithoutOutcomesClient;
import io.fluxzero.sdk.persisting.eventsourcing.Apply;
import io.fluxzero.sdk.test.TestFixture;
import io.fluxzero.sdk.tracking.handling.HandleCommand;
import io.fluxzero.sdk.tracking.handling.HandleCustom;
import io.fluxzero.sdk.tracking.handling.HandleEvent;
import io.fluxzero.sdk.tracking.handling.HandleNotification;
import io.fluxzero.sdk.tracking.handling.HandleQuery;
import io.fluxzero.sdk.tracking.handling.MetadataParameterResolver;
import io.fluxzero.sdk.tracking.handling.PayloadParameterResolver;
import jakarta.annotation.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.lang.annotation.Annotation;
import java.lang.reflect.Method;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CopyOnWriteArraySet;

import static io.fluxzero.sdk.tracking.handling.authentication.AbstractUserProvider.DEFAULT_USER_KEY;
import static io.fluxzero.sdk.tracking.handling.authentication.AbstractUserProvider.USE_USER_ID_METADATA_PROPERTY;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/** Covers which user a {@link User} parameter receives while stored events are replayed to rebuild state. */
class ReplayUserResolutionTest {
    private static final List<Boolean> liveUserMetadata = new CopyOnWriteArrayList<>();

    private final DraftId draftId = new DraftId("d1");
    private final Sender alice = new Sender("alice");
    private final Sender bob = new Sender("bob");
    private final Set<String> unresolvable = new CopyOnWriteArraySet<>();
    private volatile Sender systemUser;

    private TestFixture fixture(boolean async, boolean idMetadata, String property, Boolean value) {
        var builder = builder(property, value);
        return (async ? TestFixture.createAsync(builder) : TestFixture.create(builder))
                .withProperty(USE_USER_ID_METADATA_PROPERTY, idMetadata);
    }

    private FluxzeroBuilder builder(String property, Boolean value) {
        return DefaultFluxzero.builder()
                .addPropertySource(name -> value != null && name.equals(property) ? value.toString() : null)
                .registerUserProvider(new AbstractUserProvider(Sender.class) {
                    @Override
                    public User getUserById(Object id) {
                        return id instanceof Sender sender ? sender
                                : unresolvable.contains(id.toString()) ? null : new Sender(id.toString());
                    }

                    @Override
                    public User getSystemUser() { return systemUser; }

                });
    }

    @ParameterizedTest
    @CsvSource({"false,false", "false,true", "true,false", "true,true"})
    void modelReplayYieldsTheStoredSender(boolean async, boolean idMetadata) {
        fixture(async, idMetadata, null, null).givenCommandsByUser(alice, new CreateDraft(draftId))
                .whenApplying(fc -> bob.apply(() -> Fluxzero.loadModel(draftId).get()))
                .expectResult(new Draft(draftId, "alice"));
    }

    /** As in a web handler: the update that it commits does not carry the user of the request. */
    @ParameterizedTest
    @CsvSource({"false,PARAMETER", "false,ID", "false,STATIC", "true,PARAMETER", "true,ID", "true,STATIC"})
    void aModelKeepsAnActiveUserThatItsEventDoesNotIdentify(boolean async, UserSource source) {
        fixture(async, true, null, null)
                .given(fc -> alice.run(() -> Fluxzero.assertAndApply(switch (source) {
                    case PARAMETER -> new CreateDraft(draftId);
                    case ID -> new CreateDraftById(draftId);
                    case STATIC -> new CreateDraftStatically(draftId);
                })))
                .whenApplying(fc -> bob.apply(() -> Fluxzero.loadModel(draftId).get()))
                .expectResult(new Draft(draftId, "alice"));
    }

    enum UserSource { PARAMETER, ID, STATIC }

    @ParameterizedTest
    @CsvSource({"false,,no sender", "true,,no sender", "false,false,no sender", "true,false,no sender",
            "false,true,bob", "true,true,bob"})
    void modelReplayHasNoActiveUserFallbackUnlessEnabled(boolean async, Boolean property, String expected) {
        fixture(async, true, ApplicationProperties.MODEL_REPLAY_ACTIVE_USER_FALLBACK_PROPERTY, property)
                .givenAppliedEvents(draftId, new CreateDraft(draftId))
                .whenApplying(fc -> bob.apply(() -> Fluxzero.loadModel(draftId).get()))
                .expectResult(new Draft(draftId, expected));
    }

    /** The commit of an event with only the ID of its user also stores the result, but older versions did not. */
    @ParameterizedTest
    @CsvSource({",no sender", "true,bob"})
    void modelReplayOfUnresolvableUserFollowsTheSameRule(Boolean property, String expected) {
        TestFixture.createAsync(builder(ApplicationProperties.MODEL_REPLAY_ACTIVE_USER_FALLBACK_PROPERTY, property),
                                new WithoutOutcomesClient())
                .withProperty(USE_USER_ID_METADATA_PROPERTY, true)
                .givenCommandsByUser(alice, new CreateDraft(draftId))
                .whenApplying(fc -> {
                    unresolvable.add("alice");
                    return bob.apply(() -> Fluxzero.loadModel(draftId).get());
                })
                .expectResult(new Draft(draftId, expected));
    }

    @ParameterizedTest
    @CsvSource({"false,,bob", "true,,bob", "false,true,bob", "true,true,bob",
            "false,false,no sender", "true,false,no sender"})
    void aggregateReplayFallsBackToActiveUserUnlessDisabled(boolean async, Boolean property, String expected) {
        fixture(async, true, ApplicationProperties.AGGREGATE_REPLAY_ACTIVE_USER_FALLBACK_PROPERTY, property)
                .givenAppliedEvents("legacy-1", LegacyDraft.class, new CreateLegacyDraft())
                .whenApplying(fc -> bob.apply(() -> Fluxzero.loadAggregate("legacy-1", LegacyDraft.class).get()))
                .expectResult(new LegacyDraft(expected));
    }

    @ParameterizedTest
    @CsvSource({"false,false", "false,true", "true,false", "true,true"})
    void liveApplyOfEventSourcedModelAlreadyCarriesUserMetadata(boolean async, boolean idMetadata) {
        liveUserMetadata.clear();
        fixture(async, idMetadata, null, null).whenCommandByUser(alice, new CreateProbe(new DraftId("probe")))
                .expectThat(fc -> assertEquals(List.of(true), liveUserMetadata));
    }

    @Test
    void onlyApplyMethodsTreatAStoredEventAsReplay() throws Exception {
        AbstractUserProvider provider = new AbstractUserProvider(Sender.class) {
            @Override
            public User getUserById(Object id) { return null; }

            @Override
            public User getSystemUser() { return null; }
        };
        // a stored Model event without a user of its own, received while state is being loaded
        var storedEvent = new DeserializingMessage(
                new Message(new DraftAnnounced(), Metadata.of(ModelEventMetadata.COMMIT_ID, "commit-1")),
                MessageType.EVENT, null, new JacksonSerializer());
        Method apply = Methods.class.getDeclaredMethod("apply", Sender.class, String.class);
        Method handle = Methods.class.getDeclaredMethod("handle", Sender.class, String.class);
        var userResolver = new UserParameterResolver(provider, false, true);
        var senderIdResolver = new SenderIdParameterResolver(provider);
        // a Model replay, as ImmutableRoot marks it while it applies stored events
        Object replayToken = ImmutableRoot.enterReplay(null);
        try {
            alice.run(() -> {
                assertNull(userResolver.resolve(apply.getParameters()[0], apply.getAnnotation(Apply.class))
                                   .apply(storedEvent));
                assertNull(senderIdResolver.resolve(apply.getParameters()[1], apply.getAnnotation(Apply.class))
                                   .apply(storedEvent));
                // a message handler is not a replay, whatever its annotation: it falls back to the active user
                for (Annotation handlerAnnotation : handle.getAnnotations()) {
                    assertEquals(alice, userResolver.resolve(handle.getParameters()[0], handlerAnnotation)
                            .apply(storedEvent));
                    assertEquals("alice", senderIdResolver.resolve(handle.getParameters()[1], handlerAnnotation)
                            .apply(storedEvent));
                }
            });
        } finally {
            ImmutableRoot.exitReplay(replayToken);
        }
    }

    static class Methods {
        @Apply
        Object apply(Sender sender, @SenderId String senderId) { return null; }

        @HandleEvent
        @HandleCommand
        @HandleQuery
        @HandleNotification
        @HandleCustom("custom")
        void handle(Sender sender, @SenderId String senderId) { }
    }

    public record DraftAnnounced() {
    }

    @Model(searchable = false, cached = false)
    public record Draft(@EntityId DraftId draftId, String sender) {
    }

    public record CreateDraft(DraftId draftId) {
        @Apply
        Draft apply(@Nullable Sender sender) {
            return new Draft(draftId, sender == null ? "no sender" : sender.id());
        }
    }

    public record CreateDraftById(DraftId draftId) {
        @Apply
        Draft apply(@Nullable @SenderId String sender) { return new Draft(draftId, sender); }
    }

    public record CreateDraftStatically(DraftId draftId) {
        @Apply
        Draft apply() { return new Draft(draftId, User.getCurrent().id()); }
    }

    public record CreateProbe(DraftId draftId) {
        @Apply
        Draft apply(Metadata metadata) {
            liveUserMetadata.add(metadata.containsKey(DEFAULT_USER_KEY));
            return new Draft(draftId, null);
        }
    }

    @Aggregate(searchable = false, cached = false)
    public record LegacyDraft(String sender) {
    }

    public record CreateLegacyDraft() {
        @Apply
        LegacyDraft apply(@Nullable Sender sender) {
            return new LegacyDraft(sender == null ? "no sender" : sender.id());
        }
    }

    public record Sender(String id) implements User {
        @Override
        public boolean hasRole(String role) { return false; }
    }

    public static class DraftId extends Id<Draft> {
        public DraftId(String value) { super(value); }
    }

    record History(String value) {
        @Apply History general(Metadata metadata, Object event) { return new History("general"); }
        @Apply History specific(CharSequence event) { return new History("specific"); }
    }

    @Test
    void replayKeepsTheOriginalApplyMethodForStoredEvents() {
        var helper = new DefaultEntityHelper(List.of(new MetadataParameterResolver(), new PayloadParameterResolver()),
                                             true, false);
        var root = ImmutableAggregateRoot.<History>builder().id("test").type(History.class)
                .value(new History("start")).build();
        var event = new DeserializingMessage(new Message("value"), MessageType.EVENT, null);
        assertEquals(new History("general"), helper.applyInvoker(event, root, false, true).orElseThrow().invoke());
    }
}
