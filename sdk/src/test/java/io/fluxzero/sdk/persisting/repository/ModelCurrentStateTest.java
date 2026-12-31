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
package io.fluxzero.sdk.persisting.repository;

import java.util.List;
import io.fluxzero.sdk.modeling.Graph;
import io.fluxzero.sdk.modeling.WithoutOutcomesClient;
import io.fluxzero.common.api.search.GetDocument;
import io.fluxzero.common.api.search.GetDocumentResult;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.common.Message;
import io.fluxzero.sdk.common.serialization.jackson.JacksonSerializer;
import io.fluxzero.sdk.configuration.DefaultFluxzero;
import io.fluxzero.sdk.configuration.client.LocalClient;
import io.fluxzero.sdk.modeling.EntityId;
import io.fluxzero.sdk.modeling.Model;
import io.fluxzero.sdk.modeling.ModelPersistence;
import io.fluxzero.sdk.persisting.eventsourcing.Apply;
import io.fluxzero.sdk.persisting.eventsourcing.EventSourcingException;
import io.fluxzero.sdk.persisting.search.client.InMemorySearchStore;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class ModelCurrentStateTest {

    @Test
    void distinguishesMissingDeletedAndUnavailableDocuments() {
        var client = new ControlledDocuments();
        try (Fluxzero app = app(client, new JacksonSerializer())) {
            var missing = app.modelRepository().loadCurrentState("missing", Account.class);
            assertNull(missing.head());
            assertFalse(missing.isPresent());
            commit(app, new Create("account", "first"));
            var current = app.modelRepository().loadCurrentState("account", Account.class);
            assertTrue(current.isPresent());
            GetDocumentResult first = client.getSearchClient().fetchModelDocument(new GetDocument("account", "$modelGraphComponents/Account", true, true));
            commit(app, new Create("account", "second"));
            doReturn(first).when(client.getSearchClient()).fetchModelDocument(any());
            var stale = assertThrows(EventSourcingException.class,
                    () -> app.modelRepository().loadCurrentState("account", Account.class));
            assertTrue(stale.getMessage().contains("no document matching head"));
            doReturn(new GetDocumentResult(0, null)).when(client.getSearchClient()).fetchModelDocument(any());
            assertThrows(EventSourcingException.class,
                    () -> app.modelRepository().loadCurrentState("account", Account.class));
            doCallRealMethod().when(client.getSearchClient()).fetchModelDocument(any());
            commit(app, new Delete("account"));
            var deleted = app.modelRepository().loadCurrentState("account", Account.class);
            assertFalse(deleted.isPresent());
            assertTrue(deleted.head().isDeleted());
        }
    }

    @Test
    void anOlderRuntimeAlsoTellsThatAModelIsMissingOrDeleted() {
        try (Fluxzero app = app(new WithoutOutcomesClient(), new JacksonSerializer())) {
            commit(app, new Create("account", "first"));
            commit(app, new Delete("account"));
            assertNull(app.modelRepository().loadCurrentState("missing", Account.class).head());
            assertTrue(app.modelRepository().loadCurrentState("account", Account.class).head().isDeleted());
            app.execute(fc -> List.of("missing", "account").forEach(id -> {
                Graph<Account> account = Fluxzero.loadGraph(id, Account.class);
                account.reindex();
                assertTrue(account.isEmpty());
            }));
        }
    }

    @Test
    void rejectsReplayOnlyModelsAndUnsupportedCustomRepositories() {
        try (Fluxzero app = app(LocalClient.newInstance(), new JacksonSerializer())) {
            var failure = assertThrows(EventSourcingException.class,
                    () -> app.modelRepository().loadCurrentState("history", ReplayOnly.class));
            assertTrue(failure.getMessage().contains("requires a maintained Model document"));
        }
        ModelRepository custom = mock(ModelRepository.class, CALLS_REAL_METHODS);
        assertThrows(UnsupportedOperationException.class, () -> custom.loadCurrentState("account", Account.class));
        verify(custom, never()).load(anyString(), any());
    }

    @Test
    void boundsVerificationWhenDocumentKeepsAdvancing() {
        var client = new ControlledDocuments();
        var reads = new AtomicInteger();
        try (Fluxzero app = app(client, new JacksonSerializer())) {
            commit(app, new Create("account", "first"));
            doAnswer(invocation -> {
                commit(app, new Create("account", "version-" + reads.incrementAndGet()));
                return invocation.callRealMethod();
            }).when(client.getSearchClient()).fetchModelDocument(any());
            var failure = assertThrows(EventSourcingException.class,
                    () -> app.modelRepository().loadCurrentState("account", Account.class));
            assertTrue(failure.getMessage().contains("kept moving during verification"));
            assertEquals(8, reads.get());
        }
    }

    private Fluxzero app(LocalClient client, JacksonSerializer serializer) {
        return DefaultFluxzero.builder().disableKeepalive().disableShutdownHook().disableAutomaticModelCaching()
                .replaceSerializer(serializer).build(client);
    }

    private void commit(Fluxzero app, Object command) {
        app.apply(fc -> fc.executeModelCommit(new Message(command)).join());
    }

    private static class ControlledDocuments extends LocalClient {
        ControlledDocuments() { super(null); }
        @Override protected InMemorySearchStore createSearchClient() { return spy(super.createSearchClient()); }
        @Override public InMemorySearchStore getSearchClient() { return (InMemorySearchStore) super.getSearchClient(); }
    }

    @Model(searchable = true, persistence = {ModelPersistence.EVENT_SOURCED, ModelPersistence.DOCUMENT})
    record Account(@EntityId String id, String value) {}

    @Model(searchable = false) record ReplayOnly(@EntityId String id) {}

    record Create(String id, String value) {
        @Apply Account apply(@jakarta.annotation.Nullable Account existing) { return new Account(id, value); }
    }

    record Delete(String id) {
        @Apply Account apply(Account account) { return null; }
    }
}
