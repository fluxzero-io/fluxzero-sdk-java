/*
 * Copyright (c) Fluxzero IP B.V. or its affiliates. All Rights Reserved.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.fluxzero.sdk.publishing.correlation;

import io.fluxzero.common.Guarantee;
import io.fluxzero.common.MessageType;
import io.fluxzero.common.api.Metadata;
import io.fluxzero.common.api.modeling.ModelEventMetadata;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.common.Message;
import io.fluxzero.sdk.common.serialization.DeserializingMessage;
import io.fluxzero.sdk.configuration.DefaultFluxzero;
import io.fluxzero.sdk.modeling.EntityId;
import io.fluxzero.sdk.modeling.Graph;
import io.fluxzero.sdk.modeling.Model;
import io.fluxzero.sdk.persisting.eventsourcing.Apply;
import io.fluxzero.sdk.test.TestFixture;
import io.fluxzero.sdk.tracking.handling.HandleCustom;
import io.fluxzero.sdk.tracking.handling.HandleEvent;
import io.fluxzero.sdk.tracking.handling.authentication.FixedUserProvider;
import io.fluxzero.sdk.tracking.handling.authentication.User;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Stream;

import static io.fluxzero.common.api.modeling.ModelEventMetadata.ALIAS_BINDINGS;
import static io.fluxzero.common.api.modeling.ModelEventMetadata.CASCADE_SUBSTEPS;
import static io.fluxzero.common.api.modeling.ModelEventMetadata.COMMIT_ID;
import static io.fluxzero.common.api.modeling.ModelEventMetadata.SUBSTEP;
import static org.junit.jupiter.api.Assertions.*;

class ModelEventCorrelationTest {
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void customRelayPreservesMetadataWithoutMakingDerivedEventsModelChanges(boolean async) {
        var handler = new Relay();
        var changes = new Changes();
        var actor = new Actor("example-user");
        var builder = DefaultFluxzero.builder().registerUserProvider(new FixedUserProvider(actor));
        var fixture = async ? TestFixture.createAsync(builder, Item.class, Receipt.class, handler, changes)
                : TestFixture.create(builder, Item.class, Receipt.class, handler, changes);
        try {
            fixture.whenCommandByUser(actor, new Message(new CreateItem("item"),
                            Metadata.of("$traceId", "example-trace").withTrace("request", "example-request")))
                    .expectSuccessfulResult().expectNoErrors();

            assertEquals(1, handler.sourceEvents.size());
            assertEquals(1, handler.derivedEvents.size());
            assertEquals(1, handler.receiptEvents.size());
            assertEquals(List.of("item"), changes.changedItems);
            var source = handler.sourceEvents.getFirst();
            var derived = handler.derivedEvents.getFirst();
            var receipt = handler.receiptEvents.getFirst();
            assertNotNull(ModelEventMetadata.readBoundary(source.getMetadata()));
            assertNotNull(ModelEventMetadata.readBoundary(receipt.getMetadata()));
            assertNotEquals(source.getMetadata().get(COMMIT_ID), receipt.getMetadata().get(COMMIT_ID));
            assertNotEquals(source.getMessageId(), derived.getMessageId());
            assertNoModelIdentity(derived.getMetadata());
            assertEquals("example-request", derived.getMetadata().get("$trace.request"));
            assertEquals("example-trace", source.getMetadata().get("$traceId"));
            assertEquals(source.getMetadata().get("$traceId"), derived.getMetadata().get("$traceId"));
            assertNotNull(source.getMetadata().get("$user"));
            assertEquals(source.getMetadata().get("$user"), derived.getMetadata().get("$user"));
            assertEquals("example-user", handler.derivedActor);
        } finally {
            fixture.getFluxzero().close();
        }
    }

    @ParameterizedTest
    @EnumSource(value = MessageType.class, names = {"CUSTOM", "COMMAND", "QUERY", "WEBREQUEST"})
    void explicitOutgoingModelIdentityRemainsOwnedByThePublisher(MessageType requestType) {
        var source = Metadata.of(COMMIT_ID, "source", SUBSTEP, "0", ALIAS_BINDINGS, "{}", CASCADE_SUBSTEPS, "1");
        var target = Metadata.of(COMMIT_ID, "target", SUBSTEP, "2", ALIAS_BINDINGS, "{}", CASCADE_SUBSTEPS, "3");
        var incoming = new DeserializingMessage(new Message("input", source),
                requestType, requestType == MessageType.CUSTOM ? "example-workflow" : null, null);
        var outgoing = incoming.apply(ignored -> new CorrelatingInterceptor()
                .interceptDispatch(new Message("output", target), MessageType.EVENT, null));
        for (String key : List.of(COMMIT_ID, SUBSTEP, ALIAS_BINDINGS, CASCADE_SUBSTEPS)) {
            assertEquals(target.get(key), outgoing.getMetadata().get(key));
        }
        assertEquals(source, incoming.getMetadata());
    }

    @ParameterizedTest
    @EnumSource(value = MessageType.class, names = {"CUSTOM", "COMMAND", "QUERY", "WEBREQUEST"})
    void everyRequestKeepsItsSourceContextWhilePublishingAnIndependentEvent(MessageType requestType) {
        var metadata = Metadata.of(COMMIT_ID, "source", SUBSTEP, "0", ALIAS_BINDINGS, "{}",
                CASCADE_SUBSTEPS, "1", "$traceId", "example-trace", "$user", "example-user", "$modelExtension", "keep");
        var boundary = ModelEventMetadata.readBoundary(metadata);
        var incoming = new DeserializingMessage(new Message("input", metadata),
                requestType, requestType == MessageType.CUSTOM ? "example-workflow" : null, null);
        var outgoing = incoming.apply(ignored -> new CorrelatingInterceptor()
                .interceptDispatch(new Message("derived"), MessageType.EVENT, null));
        assertNoModelIdentity(outgoing.getMetadata());
        assertSame(metadata, incoming.getMetadata());
        assertEquals(boundary, ModelEventMetadata.readBoundary(incoming.getMetadata()));
        assertEquals("example-trace", outgoing.getMetadata().get("$traceId"));
        assertEquals("example-user", outgoing.getMetadata().get("$user"));
        assertEquals("keep", outgoing.getMetadata().get("$modelExtension"));
    }

    @ParameterizedTest
    @MethodSource("modelIdentityKeys")
    void incompleteModelMetadataIsNotInheritedEither(String key) {
        var incoming = new DeserializingMessage(new Message("input", Metadata.of(key, "source")),
                MessageType.CUSTOM, "example-workflow", null);
        var outgoing = incoming.apply(ignored -> new CorrelatingInterceptor()
                .interceptDispatch(new Message("derived"), MessageType.EVENT, null));
        assertNoModelIdentity(outgoing.getMetadata());
        assertFalse(outgoing.getMetadata().containsKey(key));
        assertEquals("source", incoming.getMetadata().get(key));
    }

    private static Stream<String> modelIdentityKeys() {
        return ModelEventMetadata.IDENTITY_KEYS.stream();
    }

    private static void assertNoModelIdentity(Metadata metadata) {
        for (String key : List.of(COMMIT_ID, SUBSTEP, ALIAS_BINDINGS, CASCADE_SUBSTEPS)) {
            assertFalse(metadata.containsKey(key), () -> "Derived event inherited " + key);
        }
    }

    static class Relay {
        final List<Message> sourceEvents = new CopyOnWriteArrayList<>();
        final List<Message> derivedEvents = new CopyOnWriteArrayList<>();
        final List<Message> receiptEvents = new CopyOnWriteArrayList<>();
        volatile String derivedActor;

        @HandleEvent
        void relay(CreateItem event, Message message) {
            sourceEvents.add(message);
            Fluxzero.get().customGateway("example-workflow").sendAndForget(message, Guarantee.STORED).join();
        }

        @HandleCustom("example-workflow")
        void handle(CreateItem event, Message message, User user) {
            assertNotNull(ModelEventMetadata.readBoundary(message.getMetadata()));
            assertEquals(event.itemId(), Fluxzero.loadModel(event.itemId(), Item.class).get().itemId());
            assertEquals("example-user", user.id());
            Fluxzero.sendCommandAndWait(new CreateReceipt(event.itemId() + "-receipt"));
            Fluxzero.publishEvent(new ItemObserved(event.itemId()));
        }

        @HandleEvent
        void capture(ItemObserved event, Message message, User user) {
            derivedEvents.add(message);
            derivedActor = user.id();
        }

        @HandleEvent
        void capture(CreateReceipt event, Message message) { receiptEvents.add(message); }

    }

    static class Changes {
        final List<String> changedItems = new CopyOnWriteArrayList<>();

        @HandleEvent
        void changed(Graph<Item> graph) { changedItems.add(graph.get().itemId()); }
    }

    @Model(searchable = false)
    record Item(@EntityId String itemId) {}
    @Model(searchable = false)
    record Receipt(@EntityId String receiptId) {}
    record CreateItem(String itemId) {
        @Apply Item apply() { return new Item(itemId); }
    }
    record CreateReceipt(String receiptId) {
        @Apply Receipt apply() { return new Receipt(receiptId); }
    }
    record ItemObserved(String itemId) {}
    record Actor(String id) implements User {
        @Override public boolean hasRole(String role) { return false; }
    }
}
