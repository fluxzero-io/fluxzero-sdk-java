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

package io.fluxzero.sdk.publishing.dataprotection;

import io.fluxzero.common.MessageType;
import io.fluxzero.common.api.modeling.ModelDeletionCascade;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.common.Message;
import io.fluxzero.sdk.common.exception.TechnicalException;
import io.fluxzero.sdk.configuration.ApplicationProperties;
import io.fluxzero.sdk.configuration.DefaultFluxzero;
import io.fluxzero.sdk.configuration.FluxzeroBuilder;
import io.fluxzero.sdk.configuration.client.LocalClient;
import io.fluxzero.sdk.modeling.AutomaticModelHandling;
import io.fluxzero.sdk.modeling.EntityId;
import io.fluxzero.sdk.modeling.EventPublication;
import io.fluxzero.sdk.modeling.Id;
import io.fluxzero.sdk.modeling.Model;
import io.fluxzero.sdk.modeling.ModelPersistence;
import io.fluxzero.sdk.persisting.eventsourcing.Apply;
import io.fluxzero.sdk.persisting.eventsourcing.InterceptApply;
import io.fluxzero.sdk.persisting.eventsourcing.client.LocalEventStoreClient;
import io.fluxzero.sdk.persisting.keyvalue.client.InMemoryKeyValueStore;
import io.fluxzero.sdk.persisting.keyvalue.client.KeyValueClient;
import io.fluxzero.sdk.test.TestFixture;
import io.fluxzero.sdk.tracking.handling.HandleCommand;
import io.fluxzero.sdk.tracking.handling.IllegalCommandException;
import io.fluxzero.sdk.tracking.handling.validation.ValidationException;
import jakarta.validation.constraints.NotBlank;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static io.fluxzero.common.MessageType.COMMAND;
import static io.fluxzero.common.MessageType.EVENT;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.spy;

class ProtectedValueErasureTest {
    private static FluxzeroBuilder enabled() {
        return DefaultFluxzero.builder().addPropertySource(
                name -> ApplicationProperties.PROTECTED_VALUE_ERASURE_PROPERTY.equals(name) ? "true" : null);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void automaticEventKeepsTheOriginalReferenceUntilErasure(boolean async) {
        var fixture = async ? TestFixture.createAsync(enabled()) : TestFixture.create(enabled());
        var id = new ContactId("one");
        fixture.givenCommands(new Register(id, "secret"));
        var app = fixture.getFluxzero();
        String key = key(app, EVENT);
        if (async) { assertEquals(key, key(app, COMMAND)); }
        assertEquals("secret", app.keyValueStore().get(key));
        assertEquals("secret", app.modelRepository().load(id, Contact.class).get().email());
        app.modelRepository().deleteModel(id, ModelDeletionCascade.NONE).join();
        assertNull(app.keyValueStore().get(key));
        assertEquals(key, key(app, EVENT));
    }

    @Test
    void finalEventRetainsOnlyTheFieldsItReuses() throws Exception {
        var client = new ObservingClient();
        var fixture = TestFixture.createAsync(enabled(), client);
        var app = fixture.getFluxzero();
        var id = new ContactId("partial");
        fixture.givenCommands(new Verified(id, "kept", "consumed"));
        var command = app.client().getTrackingClient(COMMAND).readFromIndex(0L, 10).getLast();
        String code = (String) command.getMetadata().get("$protectedData", Map.class).get("code");
        assertEquals(List.of(code), client.released.poll(3, TimeUnit.SECONDS));
        assertNull(app.keyValueStore().get(code));
        assertEquals(key(app, COMMAND), key(app, EVENT));
        assertEquals("kept", app.keyValueStore().get(key(app, EVENT)));
    }

    @Test
    void redeliveryAfterLostAcknowledgementReleasesOnlyTheUnlinkedField() throws Exception {
        var storage = new ObservingClient();
        var client = spy(storage);
        var events = spy(storage.getEventStoreClient());
        doReturn(events).when(client).getEventStoreClient();
        var fixture = TestFixture.createAsync(enabled(), client);
        var app = fixture.getFluxzero();
        var id = new ContactId("lost-ack");
        fixture.givenCommands(new Register(id, "before"));
        doAnswer(invocation -> storage.getEventStoreClient().commitModels(invocation.getArgument(0))
                .thenApply(result -> { throw new IllegalStateException("Lost commit acknowledgement"); }))
                .when(events).commitModels(any());
        fixture.whenCommand(new VerifyChange(id, "after", "code")).expectExceptionalResult(TechnicalException.class);
        var command = app.client().getTrackingClient(COMMAND).readFromIndex(0L, 10).getLast();
        String code = (String) command.getMetadata().get("$protectedData", Map.class).get("code");
        String email = key(app, COMMAND);
        assertEquals(email, key(app, EVENT));
        assertEquals("code", app.keyValueStore().get(code));
        assertEquals("after", app.keyValueStore().get(email));

        // Deliver the original sanitized command again. Its update is now a no-op, so the SDK offers
        // both keys for release. Only the store knows which key survived the first commit.
        var retry = new Message(new VerifyChange(id, null, null), command.getMetadata())
                .withMessageId(command.getMessageId());
        fixture.whenCommand(retry).expectSuccessfulResult();
        var released = storage.released.poll(3, TimeUnit.SECONDS);
        assertNotNull(released);
        assertTrue(released.containsAll(List.of(code, email)));
        assertNull(app.keyValueStore().get(code));
        assertEquals("after", app.keyValueStore().get(email));
        assertEquals(2, app.client().getTrackingClient(EVENT).readFromIndex(0L, 10).size());
    }

    @Test
    void technicalFailureKeepsTheOriginalReferenceForRetry() {
        var client = new ObservingClient();
        var fixture = TestFixture.createAsync(enabled(), client);
        var id = new ContactId("retry");
        fixture.givenCommands(new Register(id, "first"))
                .whenCommand(new Fail(id, "retry-input")).expectExceptionalResult(TechnicalException.class);
        var app = fixture.getFluxzero();
        assertEquals("retry-input", app.keyValueStore().get(key(app, COMMAND)));
    }

    @Test
    void compatibilityModeKeepsHistoricalReferences() {
        var id = new ContactId("legacy");
        var fixture = TestFixture.createAsync().givenCommands(new Register(id, "secret"));
        var app = fixture.getFluxzero();
        String key = key(app, COMMAND);
        app.modelRepository().deleteModel(id, ModelDeletionCascade.NONE).join();
        assertEquals("secret", app.keyValueStore().get(key));
    }

    @Test
    void automaticCleanupOnlyReleasesUnusedInputsAfterHandling() throws Exception {
        var client = new ObservingClient();
        var fixture = TestFixture.createAsync(enabled(), client);
        var app = fixture.getFluxzero();
        var id = new ContactId("one");
        fixture.givenCommands(new Register(id, "first"));
        String retained = key(app, COMMAND);
        fixture.givenCommands(new Change(id, "first"));
        client.assertReleased(app);
        assertEquals("first", app.keyValueStore().get(retained));
        assertEquals(1, app.client().getTrackingClient(EVENT).readFromIndex(0L, 10).size());
        var document = new ProfileId("two");
        fixture.givenCommands(new Save(document, "second"));
        client.assertReleased(app);
        assertEquals("second", app.modelRepository().load(document, Profile.class).get().email());
        fixture.whenCommand(new Change(id, " ")).expectExceptionalResult(ValidationException.class);
        client.assertReleased(app);
        fixture.whenCommand(new Reject(id, "rejected")).expectExceptionalResult(IllegalCommandException.class);
        client.assertReleased(app);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void explicitHandlersControlTheirOwnCommandReference(boolean drop) {
        var fixture = TestFixture.createAsync(enabled().configureAutomaticModelHandling(AutomaticModelHandling.DISABLED),
                                              drop ? new LastUse() : new Retain());
        var id = new ContactId("explicit");
        fixture.givenCommands(new Register(id, "secret"));
        var app = fixture.getFluxzero();
        String command = key(app, COMMAND), event = key(app, EVENT);
        assertNotEquals(command, event);
        assertEquals("secret", app.keyValueStore().get(event));
        app.modelRepository().deleteModel(id, ModelDeletionCascade.NONE).join();
        assertNull(app.keyValueStore().get(event));
        assertEquals(drop ? null : "secret", app.keyValueStore().get(command));
    }

    private static String key(Fluxzero app, MessageType type) {
        var message = app.client().getTrackingClient(type).readFromIndex(0L, 10).getLast();
        return (String) message.getMetadata().get("$protectedData", Map.class).get("email");
    }

    private static class ObservingClient extends LocalClient {
        private final LinkedBlockingQueue<List<String>> released = new LinkedBlockingQueue<>();

        ObservingClient() { super(null); }

        @Override
        protected KeyValueClient createKeyValueClient() {
            var values = new InMemoryKeyValueStore() {
                @Override
                public CompletableFuture<Void> releaseProtectedValues(String owner, List<String> keys) {
                    return super.releaseProtectedValues(owner, keys).thenRun(() -> released.add(keys));
                }
            };
            ((LocalEventStoreClient) getEventStoreClient()).getMessageStore().configureProtectedValues(values);
            return values;
        }

        void assertReleased(Fluxzero app) throws Exception {
            String key = key(app, COMMAND);
            assertEquals(List.of(key), released.poll(3, TimeUnit.SECONDS));
            assertNull(app.keyValueStore().get(key));
        }
    }

    private static class ContactId extends Id<Contact> {
        public ContactId(String id) { super(id); }
    }

    private static class ProfileId extends Id<Profile> {
        public ProfileId(String id) { super(id); }
    }

    @Model(cached = false)
    private record Contact(@EntityId ContactId id, String email) {}

    @Model(persistence = ModelPersistence.DOCUMENT, eventPublication = EventPublication.NEVER, cached = false)
    private record Profile(@EntityId ProfileId id, String email) {}

    private record Register(ContactId id, @ProtectData String email) {
        @Apply Contact create() { return new Contact(id, email); }
    }

    private record Verified(ContactId id, @ProtectData String email, @ProtectData String code) {
        @InterceptApply Verified verify() { return new Verified(id, email, null); }
        @Apply Contact create() { return new Contact(id, email); }
    }

    private record VerifyChange(ContactId id, @ProtectData String email, @ProtectData String code) {
        @InterceptApply VerifyChange verify() { return new VerifyChange(id, email, null); }
        @Apply Contact update(Contact current) { return new Contact(id, email); }
    }

    private record Change(ContactId id, @ProtectData @NotBlank String email) {
        @Apply Contact update(Contact current) { return new Contact(id, email); }
    }

    private record Fail(ContactId id, @ProtectData String email) {
        @Apply Contact update(Contact current) { throw new IllegalStateException("Transient"); }
    }

    private record Reject(ContactId id, @ProtectData String email) {
        @Apply Contact update(Contact current) { throw new IllegalCommandException("Rejected"); }
    }

    private record Save(ProfileId id, @ProtectData String email) {
        @Apply Profile create() { return new Profile(id, email); }
    }

    private static class LastUse {
        @HandleCommand @DropProtectedData
        void handle(Register command) { Fluxzero.assertAndApply(command); }
    }

    private static class Retain {
        @HandleCommand
        void handle(Register command) { Fluxzero.assertAndApply(command); }
    }
}
