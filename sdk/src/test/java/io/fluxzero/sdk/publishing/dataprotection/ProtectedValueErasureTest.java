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

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.JsonNode;
import io.fluxzero.common.Guarantee;
import io.fluxzero.common.MessageType;
import io.fluxzero.common.ObjectUtils;
import io.fluxzero.common.api.Data;
import io.fluxzero.common.api.Metadata;
import io.fluxzero.common.api.SerializedMessage;
import io.fluxzero.common.api.modeling.CommitModels;
import io.fluxzero.common.api.modeling.CommitModelsResult;
import io.fluxzero.common.api.modeling.ModelCommitConflict;
import io.fluxzero.common.api.modeling.ModelConflictPolicy;
import io.fluxzero.common.api.modeling.ModelCommitStep;
import io.fluxzero.common.api.modeling.ModelCommitTarget;
import io.fluxzero.common.api.modeling.ModelDeletionCascade;
import io.fluxzero.common.caching.AdaptiveObjectCache;
import io.fluxzero.common.handling.HandlerFilter;
import io.fluxzero.common.handling.HandlerInvoker;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.common.AsyncCompletionScope;
import io.fluxzero.sdk.common.Message;
import io.fluxzero.sdk.common.Order;
import io.fluxzero.sdk.common.exception.TechnicalException;
import io.fluxzero.sdk.common.serialization.DeserializingMessage;
import io.fluxzero.sdk.common.serialization.casting.Upcast;
import io.fluxzero.sdk.configuration.ApplicationProperties;
import io.fluxzero.sdk.configuration.DefaultFluxzero;
import io.fluxzero.sdk.configuration.FluxzeroBuilder;
import io.fluxzero.sdk.configuration.client.LocalClient;
import io.fluxzero.sdk.modeling.AutomaticModelHandling;
import io.fluxzero.sdk.modeling.EntityId;
import io.fluxzero.sdk.modeling.EventPublication;
import io.fluxzero.sdk.modeling.Id;
import io.fluxzero.sdk.modeling.Model;
import io.fluxzero.sdk.modeling.ModelConflictResolver;
import io.fluxzero.sdk.modeling.ModelPersistence;
import io.fluxzero.sdk.persisting.eventsourcing.Apply;
import io.fluxzero.sdk.persisting.eventsourcing.InterceptApply;
import io.fluxzero.sdk.persisting.eventsourcing.client.EventStoreClient;
import io.fluxzero.sdk.persisting.eventsourcing.client.InMemoryEventStore;
import io.fluxzero.sdk.persisting.eventsourcing.client.LocalEventStoreClient;
import io.fluxzero.sdk.persisting.keyvalue.client.InMemoryKeyValueStore;
import io.fluxzero.sdk.persisting.keyvalue.client.KeyValueClient;
import io.fluxzero.sdk.persisting.repository.DefaultModelRepository;
import io.fluxzero.sdk.publishing.DispatchInterceptor;
import io.fluxzero.sdk.publishing.LocalOnly;
import io.fluxzero.sdk.test.TestFixture;
import io.fluxzero.sdk.tracking.Tracker;
import io.fluxzero.sdk.tracking.client.TrackingClient;
import io.fluxzero.sdk.tracking.handling.HandleCommand;
import io.fluxzero.sdk.tracking.handling.HandlerInterceptor;
import io.fluxzero.sdk.tracking.handling.IllegalCommandException;
import io.fluxzero.sdk.tracking.handling.Invocation;
import io.fluxzero.sdk.tracking.handling.LocalHandler;
import io.fluxzero.sdk.tracking.handling.validation.ValidationException;
import jakarta.validation.constraints.NotBlank;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.stream.Stream;

import static io.fluxzero.common.MessageType.COMMAND;
import static io.fluxzero.common.MessageType.EVENT;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.spy;

class ProtectedValueErasureTest {
    private static FluxzeroBuilder enabled() {
        return DefaultFluxzero.builder().addPropertySource(
                name -> ApplicationProperties.MANAGE_PROTECTED_DATA_LIFECYCLE_PROPERTY.equals(name)
                        || ApplicationProperties.DROP_ON_MODEL_DELETION_PROPERTY.equals(name) ? "true" : null);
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
    void retriesCannotRecreateErasedValuesAndKeptValuesCanBeLinkedAgain() {
        var store = new InMemoryKeyValueStore();
        String key = "fz-protected-1:retained";
        var value = new Data<>(new byte[]{42}, "secret", 0, "application/json");
        store.putProtectedValue("command", key, value).join();
        store.putProtectedValue("command", key, value).join();
        store.verifyProtectedValue("command", key, value).join();
        assertTrue(store.verifyProtectedValue("other", key, value).isCompletedExceptionally());
        for (String id : List.of("a", "b")) {
            var target = ModelCommitTarget.builder().modelId(id).build();
            var step = new ModelCommitStep(null, false, List.of(target));
            var commit = new CommitModels(id, -1, List.of(id), List.of(step),
                    io.fluxzero.common.api.modeling.ModelConflictPolicy.ACCEPT, io.fluxzero.common.Guarantee.STORED, false);
            commit.setProtectedValueKeys(List.of(List.of(key)));
            store.link(commit);
            store.erase(java.util.Set.of(id), id.equals("b"));
            store.releaseProtectedValues("command", List.of(key)).join();
            assertEquals(id.equals("a") ? value : null, store.getValue(key));
        }
        assertTrue(store.verifyProtectedValue("command", key, value).isCompletedExceptionally());
        assertNull(store.getValue(key));
        for (String other : List.of("fz-protected-1:released", "fz-protected-1:dropped")) {
            store.putProtectedValue("command", other, value).join();
            if (other.endsWith("released")) {
                store.releaseProtectedValues("command", List.of(other)).join();
            } else {
                store.deleteValue(other, io.fluxzero.common.Guarantee.STORED).join();
            }
            assertTrue(store.verifyProtectedValue("command", other, value).isCompletedExceptionally());
            assertNull(store.getValue(other));
        }
    }

    @Test
    void rejectedWriteDoesNotReserveAnOrdinaryKey() {
        var store = new InMemoryKeyValueStore();
        String key = "fz-protected-1:ordinary";
        var value = new Data<>(new byte[]{42}, "secret", 0, "application/json");
        store.putValue(key, value, Guarantee.STORED).join();
        assertTrue(store.putProtectedValue("owner", key, value).isCompletedExceptionally());
        assertEquals(value, store.getValue(key));
        store.deleteValue(key, Guarantee.STORED).join();
        store.putProtectedValue("owner", key, value).join();
        assertEquals(value, store.getValue(key));
    }

    @ParameterizedTest
    @CsvSource({"false,false", "true,false", "false,true"})
    void conflictingAttemptsReleaseOnlyDiscardedEventCopies(boolean automatic, boolean distinct) throws Exception {
        var storage = new ObservingClient();
        var id = new ContactId("conflict");
        try (var app = enabled().build(storage); var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            app.execute(fc -> Fluxzero.assertAndApply(new Register(id, "first")));
            app.commandGateway().registerHandler(Contact.class);
            app.commandGateway().setSelfHandlerFilter(HandlerFilter.ALWAYS_HANDLE);
            var barrier = new CountDownLatch(2);
            var tasks = Stream.of("NEW", distinct ? "OTHER" : "NEW").map(value -> pool.submit(() ->
                    app.execute(fc -> {
                        ConcurrentChange.bothApplying.set(barrier);
                        try {
                            var command = new ConcurrentChange(id, value);
                            if (automatic) { fc.commandGateway().sendAndWait(command); }
                            else { Fluxzero.assertAndApply(command); }
                        } finally {
                            ConcurrentChange.bothApplying.remove();
                        }
                    }))).toList();
            for (var task : tasks) { task.get(10, TimeUnit.SECONDS); }
            int accepted = distinct ? 3 : 2;
            assertEquals(accepted, storage.getTrackingClient(EVENT).readFromIndex(0L, 10).size());
            assertTrue(storage.stored.size() >= 3);
            assertEquals(accepted, storage.stored.stream().filter(k -> app.keyValueStore().get(k) != null).count());
            assertNotNull(app.modelRepository().load(id, Contact.class).get().email());
            app.modelRepository().deleteModel(id, ModelDeletionCascade.NONE, true).join();
            storage.stored.forEach(k -> assertNull(app.keyValueStore().get(k)));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void repeatedConflictsWaitForDefinitiveCompletionBeforeRelease(boolean uncertain) {
        var storage = new ObservingClient();
        var client = spy(storage);
        var events = spy(storage.getEventStoreClient());
        doReturn(events).when(client).getEventStoreClient();
        var attempts = new AtomicInteger();
        var id = new ContactId("repeated");
        doAnswer(invocation -> {
            CommitModels request = invocation.getArgument(0);
            assertTrue(storage.released.isEmpty());
            if (attempts.incrementAndGet() == 3 && uncertain) {
                return CompletableFuture.failedFuture(new IllegalStateException("Unknown outcome"));
            }
            return CompletableFuture.completedFuture(CommitModelsResult.conflict(
                    request.getRequestId(), request.getCommitId(),
                    List.of(new ModelCommitConflict(id.toString(), -1L, -1L)), attempts.get() < 3));
        }).when(events).commitModels(any());
        try (var app = enabled().configureModelConflictHandling(ModelConflictPolicy.RETRY,
                ModelConflictResolver.retryIfAllowed(), 2).build(client)) {
            assertThrows(RuntimeException.class, () -> app.execute(fc ->
                    Fluxzero.assertAndApply(new Register(id, "first"))));
            assertEquals(3, attempts.get());
            assertEquals(1, storage.stored.size());
            assertEquals(uncertain ? "first" : null, app.keyValueStore().get(storage.stored.element()));
            assertEquals(uncertain ? 0 : 1, storage.released.size());
        }
    }

    @Test
    void duplicateCommitReleasesOnlyTheExtraEventCopy() {
        var client = new ObservingClient();
        var id = new ContactId("duplicate");
        try (var app = enabled().build(client)) {
            app.execute(fc -> {
                fc.executeModelCommit(new Message(new Register(id, "first"))).join();
                var change = new Message(new Append(id, "second")).withMessageId("stable");
                fc.executeModelCommit(change).join();
                String accepted = key(fc, EVENT);
                fc.executeModelCommit(change).join();
                assertEquals(2, client.getTrackingClient(EVENT).readFromIndex(0L, 10).size());
                assertEquals("firstsecond", fc.modelRepository().load(id, Contact.class).get().email());
                assertEquals("second", fc.keyValueStore().get(accepted));
                assertEquals(2, client.stored.stream().filter(k -> fc.keyValueStore().get(k) != null).count());
                fc.modelRepository().deleteModel(id, ModelDeletionCascade.NONE, true).join();
                client.stored.forEach(k -> assertNull(fc.keyValueStore().get(k)));
            });
        }
    }

    @Test
    void redeliveringTheSamePreparedCommitKeepsTheAcceptedEventValue() {
        var storage = new ObservingClient();
        var client = spy(storage);
        var events = spy(storage.getEventStoreClient());
        doReturn(events).when(client).getEventStoreClient();
        doAnswer(invocation -> {
            CommitModels request = invocation.getArgument(0);
            var store = storage.getEventStoreClient();
            // The local store assigns the event index in place. Both deliveries start from the original wire data.
            var wire = io.fluxzero.common.serialization.JsonUtils.valueToTree(request);
            return store.commitModels(io.fluxzero.common.serialization.JsonUtils.convertValue(wire, CommitModels.class))
                    .thenCompose(ignored -> store.commitModels(
                            io.fluxzero.common.serialization.JsonUtils.convertValue(wire, CommitModels.class)));
        }).when(events).commitModels(any());
        try (var app = enabled().build(client)) {
            var id = new ContactId("same-request");
            app.execute(fc -> fc.executeModelCommit(new Message(new Register(id, "secret"))).join());
            assertEquals(1, storage.stored.size());
            var accepted = key(app, EVENT);
            assertEquals(List.of(accepted), storage.released.poll());
            assertEquals("secret", app.keyValueStore().get(accepted));
            app.modelRepository().deleteModel(id, ModelDeletionCascade.NONE, true).join();
            assertNull(app.keyValueStore().get(accepted));
        }
    }

    @Test
    void failedDuplicateCleanupDoesNotFailAnAcceptedCommitOrItsEnclosingScope() {
        var client = new ObservingClient();
        var id = new ContactId("cleanup-failure");
        try (var app = enabled().build(client)) {
            app.execute(fc -> {
                fc.executeModelCommit(new Message(new Register(id, "first"))).join();
                var change = new Message(new Append(id, "second")).withMessageId("retry");
                fc.executeModelCommit(change).join();
                client.failRelease = true;
                AsyncCompletionScope.runAndAwait(() -> fc.executeModelCommit(change).join());
                assertFalse(client.failRelease);
                assertEquals("second", fc.keyValueStore().get(key(fc, EVENT)));
            });
        }
    }

    @Test
    void retryAfterTemporaryReadFailureReleasesUnusedInput() throws Exception {
        var client = new ObservingClient();
        var fixture = TestFixture.createAsync(enabled().configureDefaultConsumer(COMMAND, configuration ->
                configuration.toBuilder().errorHandler((error, description, retry) -> {
                    try {
                        return retry.call();
                    } catch (Exception failure) {
                        return failure;
                    }
                }).build()), client);
        var id = new ContactId("retry-noop");
        fixture.givenCommands(new Register(id, "first"));
        client.failRead.set(true);
        fixture.whenCommand(new Change(id, "first")).expectSuccessfulResult();
        var app = fixture.getFluxzero();
        client.assertReleased(app);
        assertEquals("first", app.keyValueStore().get(key(app, EVENT)));
    }

    @Test
    void forcedLocalOnlyModelUsesManagedEventKeysWithCustomLocalStore() {
        var client = new LocalClient(null) {
            @Override
            protected KeyValueClient createKeyValueClient() {
                return new InMemoryKeyValueStore();
            }
        };
        try (var app = enabled().build(client)) {
            app.commandGateway().registerHandler(Contact.class);
            app.commandGateway().setSelfHandlerFilter(HandlerFilter.ALWAYS_HANDLE);
            var id = new ContactId("local");
            app.execute(fc -> fc.commandGateway().sendAndWait(new LocalRegister(id, "secret")));
            var key = key(app, EVENT);
            assertTrue(key.startsWith("fz-protected-1:"));
            assertEquals("secret", app.modelRepository().load(id, Contact.class).get().email());
            app.modelRepository().deleteModel(id, ModelDeletionCascade.NONE, true).join();
            assertNull(app.keyValueStore().get(key));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void forcedLocalOnlyModelUsesOrdinaryKeysWithLegacyStore(boolean reselect) {
        var client = new LocalClient(null) {
            @Override
            protected KeyValueClient createKeyValueClient() {
                var wrapper = org.mockito.Mockito.mock(KeyValueClient.class,
                        org.mockito.AdditionalAnswers.delegatesTo(new InMemoryKeyValueStore()));
                doReturn(false).when(wrapper).supportsProtectedValueErasure();
                return wrapper;
            }
        };
        var builder = enabled();
        if (reselect) { builder.addHandlerInterceptor(new AddMetadata(), COMMAND); }
        try (var app = builder.build(client)) {
            app.commandGateway().registerHandler(Contact.class);
            app.commandGateway().setSelfHandlerFilter(HandlerFilter.ALWAYS_HANDLE);
            var id = new ContactId("local-legacy");
            app.execute(fc -> fc.commandGateway().sendAndWait(new LocalRegister(id, "secret")));
            assertFalse(key(app, EVENT).startsWith("fz-protected-1:"));
            assertEquals("secret", app.modelRepository().load(id, Contact.class).get().email());
        }
    }

    @Order(-1)
    private static class AddMetadata implements HandlerInterceptor {
        @Override
        public Function<DeserializingMessage, Object> interceptHandling(
                Function<DeserializingMessage, Object> next,
                HandlerInvoker invoker) {
            return message -> next.apply(message.withMetadata(message.getMetadata().with("extra", "true")));
        }
    }

    @Test
    void versionedDefaultsKeepLegacyWritesAndUnqualifiedDeletesOnAnOlderPeer() {
        var client = new LocalClient(null) {
            @Override
            protected KeyValueClient createKeyValueClient() {
                return new InMemoryKeyValueStore() {
                    @Override public boolean supportsProtectedValueErasure() { return false; }
                };
            }

            @Override
            protected EventStoreClient createEventStoreClient() {
                var events = spy(super.createEventStoreClient());
                doReturn(false).when(events).supportsProtectedValueErasure();
                return events;
            }
        };
        var builder = DefaultFluxzero.builder().replacePropertySource(existing -> name ->
                ApplicationProperties.DEFAULTS_VERSION_PROPERTY.equals(name) ? "2026.12.20" : existing.get(name));
        var fixture = TestFixture.createAsync(builder, client);
        var id = new ContactId("legacy-peer");
        fixture.givenCommands(new Register(id, "secret"));
        var app = fixture.getFluxzero();
        String key = key(app, EVENT);
        assertEquals(key(app, COMMAND), key);
        assertFalse(key.startsWith("fz-protected-1:"));
        var metadata = client.getTrackingClient(COMMAND).readFromIndex(0L, 10).getLast().getMetadata();
        assertFalse(metadata.containsKey("$protectedDataOwner"));
        assertEquals(client.namespace(), metadata.get("$protectedDataNamespace"));
        assertThrows(UnsupportedOperationException.class, () ->
                app.modelRepository().planDeletion(id, ModelDeletionCascade.DESCENDANTS, true));
        var failure = assertThrows(java.util.concurrent.CompletionException.class, () ->
                app.modelRepository().deleteModel(id, ModelDeletionCascade.NONE, true).join());
        assertInstanceOf(UnsupportedOperationException.class, failure.getCause());
        Logger logger = (Logger) org.slf4j.LoggerFactory.getLogger(DefaultModelRepository.class);
        var appender = new ListAppender<ILoggingEvent>();
        appender.start();
        logger.addAppender(appender);
        try {
            var plan = app.modelRepository().planDeletion(id, ModelDeletionCascade.DESCENDANTS);
            assertFalse(plan.isDropProtectedData());
            app.modelRepository().deleteModel(plan).join();
            assertEquals("secret", app.keyValueStore().get(key));
            var other = new ContactId("direct");
            fixture.givenCommands(new Register(other, "secret"));
            assertEquals(1, app.modelRepository().deleteModel(other, ModelDeletionCascade.NONE).join().getDeletedModelCount());
        } finally {
            logger.detachAppender(appender);
            appender.stop();
        }
        assertEquals(1, appender.list.stream().filter(entry -> entry.getMessage().contains(
                "Model deletion will retain protected values")).count());
    }

    @Test
    void managedKeyValueStoreDoesNotReleaseInputsWhileModelWriterLacksSupport() throws Exception {
        var writerSupportsErasure = new AtomicBoolean(false);
        ObservingClient client = new ObservingClient() {
            @Override
            protected EventStoreClient createEventStoreClient() {
                var events = spy(super.createEventStoreClient());
                doAnswer(call -> writerSupportsErasure.get()).when(events).supportsProtectedValueErasure();
                return events;
            }
        };
        var fixture = TestFixture.createAsync(enabled(), client);
        var app = fixture.getFluxzero();
        var id = new ContactId("mixed");
        writerSupportsErasure.set(true);
        fixture.givenCommands(new Register(id, "first"));
        writerSupportsErasure.set(false);
        int stored = client.stored.size();
        assertThrows(UnsupportedOperationException.class, () -> app.execute(fc ->
                Fluxzero.assertAndApply(new Register(new ContactId("uncommittable"), "temporary"))));
        assertEquals(stored, client.stored.size());
        fixture.whenCommand(new Change(id, "second")).expectExceptionalResult(TechnicalException.class);
        assertEquals("second", app.keyValueStore().get(key(app, COMMAND)));
        assertEquals("first", app.modelRepository().load(id, Contact.class).get().email());
        assertEquals(1, client.getTrackingClient(EVENT).readFromIndex(0L, 10).size());
        fixture.whenCommand(new Change(id, "first")).expectSuccessfulResult();
        String key = key(app, COMMAND);
        assertTrue(key.startsWith("fz-protected-1:"));
        writerSupportsErasure.set(true);
        fixture.whenCommand(new Reject(id, "sentinel")).expectExceptionalResult(IllegalCommandException.class);
        client.assertReleased(app);
        assertEquals("first", app.keyValueStore().get(key));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void finalEventRetainsOnlyTheFieldsItReuses(boolean failAfterAcceptance) throws Exception {
        var client = new ObservingClient();
        var builder = enabled();
        if (failAfterAcceptance) {
            builder.addPropertySource(name -> "fluxzero.model.commitPolicy".equals(name) ? "SYNC_AFTER_HANDLER" : null)
                    .withModelCache(new AdaptiveObjectCache(100) {
                        @Override
                        public <T> T compute(Object id, BiFunction<? super Object, ? super T, ? extends T> mapping) {
                            if (!client.getTrackingClient(EVENT).readFromIndex(0L, 1).isEmpty()) {
                                throw new IllegalStateException("Local cache update failed");
                            }
                            return super.compute(id, mapping);
                        }
                    });
        }
        var fixture = TestFixture.createAsync(builder, client);
        var app = fixture.getFluxzero();
        var id = new ContactId("partial");
        var result = fixture.whenCommand(new Verified(id, "kept", "consumed"));
        if (failAfterAcceptance) { result.expectExceptionalResult(TechnicalException.class); }
        else { result.expectSuccessfulResult(); }
        var command = app.client().getTrackingClient(COMMAND).readFromIndex(0L, 10).getLast();
        String code = (String) command.getMetadata().get("$protectedData", Map.class).get("code");
        assertEquals(List.of(code), client.released.poll(3, TimeUnit.SECONDS));
        assertNull(app.keyValueStore().get(code));
        assertEquals(key(app, COMMAND), key(app, EVENT));
        assertEquals("kept", app.keyValueStore().get(key(app, EVENT)));
    }

    @ParameterizedTest
    @CsvSource({"false,false", "true,false", "false,true"})
    void redeliveryAfterLostAcknowledgementReleasesOnlyTheUnlinkedField(
            boolean serializeRequest, boolean duplicate) throws Exception {
        var storage = new ObservingClient();
        var client = spy(storage);
        var events = spy(storage.getEventStoreClient());
        doReturn(events).when(client).getEventStoreClient();
        var loseAcknowledgements = new AtomicBoolean();
        // Configure the spy before any fixture worker can call it; only toggle fault state afterwards.
        doAnswer(invocation -> {
            CommitModels request = invocation.getArgument(0);
            if (!loseAcknowledgements.get()) { return storage.getEventStoreClient().commitModels(request); }
            if (serializeRequest) {
                var json = io.fluxzero.common.serialization.JsonUtils.valueToTree(request);
                assertTrue(json.has("protectedValueKeys"));
                request = io.fluxzero.common.serialization.JsonUtils.convertValue(json, CommitModels.class);
            }
            return storage.getEventStoreClient().commitModels(request).thenApply(result -> {
                if (!result.isDuplicate()) { throw new IllegalStateException("Lost commit acknowledgement"); }
                return result;
            });
        })
                .when(events).commitModels(any());
        var fixture = TestFixture.createAsync(enabled(), client);
        var app = fixture.getFluxzero();
        var id = new ContactId("lost-ack");
        fixture.givenCommands(new Register(id, "before"));
        loseAcknowledgements.set(true);
        fixture.whenCommand(new VerifyChange(id, "after", "code")).expectExceptionalResult(TechnicalException.class);
        var command = app.client().getTrackingClient(COMMAND).readFromIndex(0L, 10).getLast();
        String code = (String) command.getMetadata().get("$protectedData", Map.class).get("code");
        String email = key(app, COMMAND);
        assertEquals(email, key(app, EVENT));
        assertEquals("code", app.keyValueStore().get(code));
        assertEquals("after", app.keyValueStore().get(email));

        // The retry either becomes a no-op or proposes both keys under the same commit ID.
        // Only the store knows which key survived the first commit.
        var retry = new Message(duplicate ? new Reevaluate(id, null, null) : new VerifyChange(id, null, null),
                                command.getMetadata())
                .withMessageId(command.getMessageId());
        fixture.whenCommand(retry).expectSuccessfulResult();
        var released = storage.released.poll(3, TimeUnit.SECONDS);
        assertNotNull(released);
        assertTrue(released.containsAll(List.of(code, email)));
        assertNull(app.keyValueStore().get(code));
        assertEquals("after", app.keyValueStore().get(email));
        assertEquals(2, app.client().getTrackingClient(EVENT).readFromIndex(0L, 10).size());
    }

    @ParameterizedTest
    @ValueSource(strings = {"read", "interceptor", "completion", "returned", "barrier"})
    void finalizedRestoreAndOuterHandlerFailuresReleaseInputs(String failurePoint) throws Exception {
        boolean readFailure = failurePoint.equals("read");
        var client = new ObservingClient();
        var fixture = TestFixture.createAsync(enabled().addHandlerInterceptor((next, invoker) -> m -> {
            Object value = next.apply(m);
            if (!readFailure && m.getPayloadClass() == Change.class) {
                if (failurePoint.equals("returned")) {
                    return new IllegalStateException("Returned failure");
                } else if (failurePoint.equals("barrier")) {
                    io.fluxzero.sdk.tracking.handling.Invocation.awaitBeforeResultPublication(
                            CompletableFuture.failedFuture(new IllegalStateException("Publication failure")));
                } else if (failurePoint.equals("completion")) {
                    io.fluxzero.sdk.tracking.handling.Invocation.validateOnHandlerCompletion(() -> {
                        throw new IllegalStateException("Late failure");
                    });
                } else {
                    throw new IllegalStateException("After handler");
                }
            }
            return value;
        }, COMMAND), client);
        var id = new ContactId("failure");
        var app = fixture.getFluxzero();
        fixture.givenCommands(new Register(id, "first"));
        client.failRead.set(readFailure);
        if (readFailure) {
            fixture.whenCommand(new Change(id, "first")).expectExceptionalResult(ValidationException.class);
        } else {
            fixture.whenCommand(new Change(id, "first")).expectExceptionalResult(TechnicalException.class);
        }
        String protectedKey = key(app, COMMAND);
        client.assertReleased(app);
        fixture.whenCommand(new Reject(id, "sentinel")).expectExceptionalResult(IllegalCommandException.class);
        client.assertReleased(app);
        assertNull(app.keyValueStore().get(protectedKey));
    }

    @ParameterizedTest
    @CsvSource({",,,false,false", "2026.12.19,,,false,false", "2026.12.20,,,true,true",
                "2026.12.21,,,true,true", "2026.12.19,true,false,true,false",
                "2026.12.20,false,true,false,true", "2026.12.20,true,false,true,false",
                "2026.12.19,false,true,false,true"})
    void defaultsAndOverridesAreIndependent(String version, String registration, String drop,
                                            boolean managed, boolean shouldDrop) {
        var builder = DefaultFluxzero.builder().replacePropertySource(existing -> name -> switch (name) {
            case ApplicationProperties.DEFAULTS_VERSION_PROPERTY -> version;
            case ApplicationProperties.MANAGE_PROTECTED_DATA_LIFECYCLE_PROPERTY -> registration;
            case ApplicationProperties.DROP_ON_MODEL_DELETION_PROPERTY -> drop;
            default -> existing.get(name);
        });
        var id = new ContactId("defaults");
        var app = TestFixture.createAsync(builder).givenCommands(new Register(id, "secret")).getFluxzero();
        String key = key(app, EVENT);
        assertEquals(managed, key.startsWith("fz-protected-1:"));
        var repo = app.modelRepository();
        var plan = repo.planDeletion(id, ModelDeletionCascade.DESCENDANTS);
        assertEquals(shouldDrop, plan.isDropProtectedData());
        var override = repo.planDeletion(id, ModelDeletionCascade.DESCENDANTS, !shouldDrop);
        assertNotEquals(plan.getFingerprint(), override.getFingerprint());
        repo.deleteModel(override).join();
        assertEquals(managed && !shouldDrop ? null : "secret", app.keyValueStore().get(key));
    }

    @Test
    void explicitKeepUnlinksAndSurvivesDelayedCommandRelease() {
        var id = new ContactId("keep");
        var app = TestFixture.createAsync(enabled()).givenCommands(new Register(id, "secret")).getFluxzero();
        var command = app.client().getTrackingClient(COMMAND).readFromIndex(0L, 10).getLast();
        String key = key(app, COMMAND);
        app.modelRepository().deleteModel("delete", id, ModelDeletionCascade.NONE, false).join();
        app.client().getKeyValueClient().releaseProtectedValues(command.getMessageId(), List.of(key)).join();
        assertEquals("secret", app.keyValueStore().get(key));
        assertThrows(java.util.concurrent.CompletionException.class,
                     () -> app.modelRepository().deleteModel("delete", id, ModelDeletionCascade.NONE, true).join());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void retryMustObserveTheFinalErrorHandlerOutcome(boolean asynchronous) throws Exception {
        var client = new ObservingClient();
        var attempts = new java.util.concurrent.atomic.AtomicInteger();
        var retryReturned = new java.util.concurrent.atomic.AtomicBoolean();
        var builder = enabled().configureDefaultConsumer(COMMAND, configuration -> configuration.toBuilder()
                .errorHandler((error, description, retry) -> {
                    if (attempts.get() == 1) {
                        try {
                            Object result = retry.call();
                            retryReturned.set(true);
                            return asynchronous ? new IllegalStateException("Retry completion failed") : result;
                        } catch (Exception failure) {
                            return failure;
                        }
                    }
                    return error;
                }).build()).addHandlerInterceptor((next, invoker) -> m -> {
                    if (m.getPayloadClass() == Change.class) {
                        if (attempts.incrementAndGet() == 1) {
                            var failure = new IllegalCommandException("Retry");
                            if (asynchronous) { return CompletableFuture.failedFuture(failure); }
                            throw failure;
                        }
                        if (!asynchronous) { throw new IllegalStateException("Transient"); }
                    }
                    return next.apply(m);
                }, COMMAND);
        var fixture = TestFixture.createAsync(builder, client);
        var app = fixture.getFluxzero();
        var id = new ContactId("retry-error");
        fixture.givenCommands(new Register(id, "second"))
                .whenCommand(new Change(id, "second")).expectExceptionalResult(TechnicalException.class);
        assertEquals(2, attempts.get());
        assertEquals(asynchronous, retryReturned.get());
        String key = key(app, COMMAND);
        client.assertReleased(app);
        fixture.whenCommand(new Reject(id, "sentinel")).expectExceptionalResult(IllegalCommandException.class);
        client.assertReleased(app);
        assertNull(app.keyValueStore().get(key));
    }

    @Test
    void splitCommandKeepsInputWhenAnotherPartFails() throws Exception {
        var client = new ObservingClient();
        var observed = new LinkedBlockingQueue<Class<?>>();
        var builder = enabled().addHandlerInterceptor((next, invoker) -> m -> {
            try { return next.apply(m); }
            finally { observed.add(m.getPayloadClass()); }
        }, COMMAND);
        var fixture = TestFixture.createAsync(builder, client).registerCasters(new SplitUpcaster())
                .registerHandlers(Contact.class, Change.class, Fail.class);
        var id = new ContactId("split");
        fixture.givenCommands(new Register(id, "first"));
        assertEquals(Register.class, observed.poll(3, TimeUnit.SECONDS));
        fixture.whenCommand(new SplitChange(id, "first"));
        var app = fixture.getFluxzero();
        String split = key(app, COMMAND);
        assertEquals(java.util.Set.of(Change.class, Fail.class),
                     java.util.Set.of(observed.poll(3, TimeUnit.SECONDS), observed.poll(3, TimeUnit.SECONDS)));
        fixture.whenCommand(new Reject(id, "sentinel")).expectExceptionalResult(IllegalCommandException.class);
        client.assertReleased(app);
        assertEquals("first", app.keyValueStore().get(split));
    }

    @Test
    void commandReleaseUsesTheOwnerBeforeSerializedIdRewriting() throws Exception {
        var client = new ObservingClient();
        var builder = enabled().addDispatchInterceptor(new DispatchInterceptor() {
            @Override public Message interceptDispatch(Message m, MessageType type, String topic) { return m; }

            @Override
            public SerializedMessage modifySerializedMessage(SerializedMessage serialized, Message message,
                                                             MessageType type, String topic) {
                if (message.getPayloadClass() == Change.class) { serialized.setMessageId("rewritten"); }
                return serialized;
            }
        }, COMMAND);
        var fixture = TestFixture.createAsync(builder, client);
        var id = new ContactId("rewrite");
        fixture.givenCommands(new Register(id, "first"));
        var app = fixture.getFluxzero();
        app.commandGateway().sendAndWait(new Change(id, "first"));
        assertEquals("rewritten", client.getTrackingClient(COMMAND).readFromIndex(0L, 10).getLast().getMessageId());
        client.assertReleased(fixture.getFluxzero());
    }

    @Test
    void publishingExistingReferencesDoesNotTransferTheRightToReleaseThem() throws Exception {
        var client = new ObservingClient();
        var fixture = TestFixture.createAsync(enabled(), client);
        var id = new ContactId("republish");
        fixture.givenCommands(new Register(id, "first"), new KeepInput(id, "first"));
        var original = client.getTrackingClient(COMMAND).readFromIndex(0L, 10).getLast();
        var app = fixture.getFluxzero();
        String key = key(app, COMMAND);
        fixture.whenCommand(new Message(new Change(id, null), original.getMetadata())).expectSuccessfulResult();
        var copy = client.getTrackingClient(COMMAND).readFromIndex(0L, 10).getLast();
        assertNotEquals(original.getMessageId(), copy.getMessageId());
        assertFalse(copy.metadataContainsKey(DataProtectionInterceptor.OWNER_METADATA_KEY));
        assertEquals(List.of(key), client.released.poll(3, TimeUnit.SECONDS));
        assertEquals("first", app.keyValueStore().get(key));
    }

    @Test
    void technicalFailureDropsUnusedInputAfterFinalHandling() throws Exception {
        var client = new ObservingClient();
        var fixture = TestFixture.createAsync(enabled(), client);
        var id = new ContactId("retry");
        fixture.givenCommands(new Register(id, "first"))
                .whenCommand(new Fail(id, "retry-input")).expectExceptionalResult(TechnicalException.class);
        var app = fixture.getFluxzero();
        client.assertReleased(app);
        assertEquals("first", app.keyValueStore().get(key(app, EVENT)));
    }

    @Test
    void technicalFailureWaitsForPositionAcknowledgement() throws Exception {
        var storing = new CompletableFuture<Void>();
        var acknowledge = new CompletableFuture<Void>();
        ObservingClient client = new ObservingClient() {
            @Override
            protected TrackingClient createTrackingClient(MessageType type, String topic) {
                var tracking = super.createTrackingClient(type, topic);
                if (type != COMMAND) { return tracking; }
                var controlled = spy(tracking);
                doAnswer(call -> {
                    storing.complete(null);
                    return acknowledge.thenCompose(ignored -> tracking.storePosition(
                            call.getArgument(0), call.getArgument(1), call.getArgument(2)));
                }).when(controlled).storePosition(anyString(), any(), anyLong());
                return controlled;
            }
        };
        var fixture = TestFixture.createAsync(enabled().addHandlerInterceptor((next, invoker) -> m -> {
            throw new IllegalStateException("Before evaluation");
        }, COMMAND), client);
        var app = fixture.getFluxzero();
        try {
            app.commandGateway().sendAndForget(Guarantee.STORED, new Register(new ContactId("position"), "input")).join();
            storing.get(3, TimeUnit.SECONDS);
            assertTrue(client.released.isEmpty());
            assertEquals("input", app.keyValueStore().get(key(app, COMMAND)));
        } finally {
            acknowledge.complete(null);
        }
        client.assertReleased(app);
    }

    @Test
    void technicalFailureWaitsForAsyncRecoveryEvenAfterPositionAcknowledgement() throws Exception {
        var stored = new CompletableFuture<Void>();
        var recovered = new CompletableFuture<Object>();
        var retryAction = new CompletableFuture<Callable<?>>();
        var client = new ObservingClient();
        var builder = enabled().configureDefaultConsumer(COMMAND, configuration -> configuration.toBuilder()
                .awaitAsyncResults(false).errorHandler((error, description, retry) -> {
                    retryAction.complete(retry);
                    return recovered;
                }).build())
                .addHandlerInterceptor((next, invoker) -> m -> {
                    if (retryAction.isDone()) { throw new IllegalStateException("Retry failed"); }
                    Tracker.current().orElseThrow().afterPositionStored(m.getIndex(), () -> stored.complete(null));
                    throw new IllegalStateException("Recover asynchronously");
                }, COMMAND);
        var app = TestFixture.createAsync(builder, client).getFluxzero();
        try {
            app.commandGateway().sendAndForget(Guarantee.STORED, new Register(new ContactId("async"), "input")).join();
            stored.get(3, TimeUnit.SECONDS);
            // The error handler may run its retry on a worker without the original message context.
            var retry = retryAction.get(3, TimeUnit.SECONDS);
            assertEquals("Retry failed", assertThrows(IllegalStateException.class, retry::call).getMessage());
            assertEquals("input", app.keyValueStore().get(key(app, COMMAND)));
            assertTrue(client.released.isEmpty());
        } finally {
            // The same reply worker must remain free to complete the release request.
            client.releaseResponse = new CompletableFuture<>();
            try {
                CompletableFuture.runAsync(() -> recovered.complete(new IllegalStateException("Handled")))
                        .get(3, TimeUnit.SECONDS);
            } finally {
                client.releaseResponse.complete(null);
            }
        }
        client.assertReleased(app);
    }

    @Test
    void timingOutThePublicCommitCannotReleaseInputWhileConflictResolutionIsPending() throws Exception {
        var storage = new ObservingClient();
        var client = spy(storage);
        var events = spy(storage.getEventStoreClient());
        doReturn(events).when(client).getEventStoreClient();
        var id = new ContactId("pending-retry");
        var attempts = new AtomicInteger();
        doAnswer(call -> {
            CommitModels request = call.getArgument(0);
            if (attempts.incrementAndGet() == 1) {
                return CompletableFuture.completedFuture(CommitModelsResult.conflict(
                        request.getRequestId(), request.getCommitId(),
                        List.of(new ModelCommitConflict(id.toString(), -1L, -1L)), true));
            }
            return storage.getEventStoreClient().commitModels(request);
        }).when(events).commitModels(any());
        var resolving = new CompletableFuture<Void>();
        var resume = new CompletableFuture<Void>();
        var stored = new CompletableFuture<Void>();
        var exposed = new CompletableFuture<CompletableFuture<Void>>();
        var builder = enabled().configureModelConflictHandling(ModelConflictPolicy.RETRY, context -> {
            resolving.complete(null);
            resume.join();
            return ModelConflictResolver.Resolution.RETRY;
        }, 1).addHandlerInterceptor((next, invoker) -> m -> {
            Tracker.current().orElseThrow().afterPositionStored(m.getIndex(), () -> stored.complete(null));
            Object value = next.apply(m);
            exposed.complete(Fluxzero.commit());
            return value;
        }, COMMAND);
        var app = TestFixture.createAsync(builder, client).getFluxzero();
        try {
            app.commandGateway().sendAndForget(Guarantee.STORED, new Verified(id, "kept", "consumed")).join();
            var commit = exposed.get(3, TimeUnit.SECONDS);
            resolving.get(3, TimeUnit.SECONDS);
            assertTrue(commit.completeExceptionally(new java.util.concurrent.TimeoutException()));
            stored.get(3, TimeUnit.SECONDS);
            assertTrue(storage.released.isEmpty());
            assertEquals("kept", app.keyValueStore().get(key(app, COMMAND)));
        } finally {
            resume.complete(null);
        }
        var original = client.getTrackingClient(COMMAND).readFromIndex(0L, 10).getLast();
        var code = original.getMetadata().get("$protectedData", Map.class).get("code");
        assertEquals(List.of(code), storage.released.poll(3, TimeUnit.SECONDS));
        assertEquals(2, attempts.get());
        assertEquals("kept", app.keyValueStore().get(key(app, EVENT)));
    }

    @Test
    void lostCommitResponseStillBlocksCleanupAfterAnInHandlerRetry() throws Exception {
        var storage = new ObservingClient();
        var client = spy(storage);
        var events = spy(storage.getEventStoreClient());
        doReturn(events).when(client).getEventStoreClient();
        var loseNextResponse = new AtomicBoolean();
        doAnswer(call -> storage.getEventStoreClient().commitModels(call.getArgument(0)).thenApply(result -> {
            if (loseNextResponse.getAndSet(false)) { throw new IllegalStateException("Lost response"); }
            return result;
        })).when(events).commitModels(any());
        var retries = new AtomicInteger();
        var stored = new CompletableFuture<Void>();
        var retryOutcome = new CompletableFuture<Void>();
        var builder = enabled().addPropertySource(
                name -> "fluxzero.model.commitPolicy".equals(name) ? "SYNC_AFTER_HANDLER" : null);
        var fixture = TestFixture.createAsync(builder.addHandlerInterceptor((next, invoker) -> m -> {
            if (m.getPayloadClass() == VerifyChange.class && retries.get() == 0) {
                Tracker.current().orElseThrow().afterPositionStored(m.getIndex(), () -> stored.complete(null));
            }
            return next.apply(m);
        }, COMMAND).configureDefaultConsumer(COMMAND, configuration ->
                configuration.toBuilder().errorHandler((error, description, retry) -> {
                    if (retries.getAndIncrement() == 0) {
                        try {
                            Object result = retry.call();
                            retryOutcome.complete(null);
                            return result;
                        } catch (Exception failed) {
                            retryOutcome.completeExceptionally(failed);
                            return failed;
                        }
                    }
                    return error;
                }).build()), client);
        var app = fixture.getFluxzero();
        var id = new ContactId("uncertain");
        fixture.givenCommands(new Register(id, "before"));
        loseNextResponse.set(true);
        var result = fixture.whenCommand(new VerifyChange(id, "after", "code"));
        retryOutcome.get(3, TimeUnit.SECONDS);
        result.expectSuccessfulResult();
        stored.get(3, TimeUnit.SECONDS);
        assertEquals(1, retries.get());
        String email = key(app, COMMAND);
        var original = client.getTrackingClient(COMMAND).readFromIndex(0L, 10).getLast();
        String code = (String) original.getMetadata().get("$protectedData", Map.class).get("code");
        fixture.whenCommand(new Reject(id, "sentinel")).expectExceptionalResult(IllegalCommandException.class);
        storage.assertReleased(app);
        assertEquals("code", app.keyValueStore().get(code));
        assertEquals("after", app.keyValueStore().get(email));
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

    @Test
    void automaticDropOverrideOnlyAffectsUnusedCommandInputs() throws Exception {
        var client = new ObservingClient();
        var fixture = TestFixture.createAsync(enabled(), client);
        var app = fixture.getFluxzero();
        var id = new ContactId("policy");
        fixture.givenCommands(new KeepInput(id, "first"));
        String linked = key(app, COMMAND);
        assertEquals(linked, key(app, EVENT));
        fixture.givenCommands(new KeepInput(id, "first"));
        String retained = key(app, COMMAND);
        fixture.givenCommands(new LastInput(id, "second"));
        String reused = key(app, COMMAND);
        assertEquals(reused, key(app, EVENT));
        fixture.givenCommands(new LastInput(id, "second"));
        client.assertReleased(app);
        assertEquals("first", app.keyValueStore().get(linked));
        assertEquals("second", app.keyValueStore().get(reused));
        app.modelRepository().deleteModel(id, ModelDeletionCascade.NONE).join();
        assertNull(app.keyValueStore().get(linked));
        assertNull(app.keyValueStore().get(reused));
        assertEquals("first", app.keyValueStore().get(retained));
    }

    @Test
    void explicitHandlerConsumesOnlyAfterItsLastUseEvenOnFailure() {
        var seen = new java.util.concurrent.atomic.AtomicReference<String>();
        var handler = new Object() {
            @HandleCommand @DropProtectedData
            void handle(Change command) {
                var app = Fluxzero.get();
                seen.set(app.keyValueStore().get(key(app, COMMAND)));
                throw new IllegalStateException("Failed after reading the value");
            }
        };
        var builder = enabled().configureAutomaticModelHandling(AutomaticModelHandling.DISABLED);
        var fixture = TestFixture.createAsync(builder, handler);
        fixture.whenCommand(new Change(new ContactId("failed"), "secret"))
                .expectExceptionalResult(TechnicalException.class);
        assertEquals("secret", seen.get());
        var app = fixture.getFluxzero();
        assertNull(app.keyValueStore().get(key(app, COMMAND)));
    }

    @Test
    void explicitDropConsumesCommandValueEvenWhenValidationRejectsIt() {
        var handler = new Object() {
            @HandleCommand @DropProtectedData
            void handle(Change command) { fail("Validation should reject the command"); }
        };
        var builder = enabled().configureAutomaticModelHandling(AutomaticModelHandling.DISABLED);
        var fixture = TestFixture.createAsync(builder, handler);
        fixture.whenCommand(new Change(new ContactId("invalid"), " "))
                .expectExceptionalResult(ValidationException.class);
        var app = fixture.getFluxzero();
        assertNull(app.keyValueStore().get(key(app, COMMAND)));
    }

    @Test
    void technicalFinalResultAlsoCompletesCleanupAfterFunctionalFailure() throws Exception {
        var client = new ObservingClient();
        var errors = new AtomicInteger();
        var builder = enabled().configureDefaultConsumer(COMMAND, configuration -> configuration.toBuilder()
                .errorHandler((error, description, retry) -> errors.incrementAndGet() == 1
                        ? new IllegalStateException("Recovery failed") : error).build())
                .addHandlerInterceptor((next, invoker) -> m -> {
                    Object result = next.apply(m);
                    if (m.getPayloadClass() == Change.class) {
                        Invocation.validateOnHandlerCompletion(() -> {
                            throw new IllegalCommandException("Rejected on completion");
                        });
                    }
                    return result;
                }, COMMAND);
        var fixture = TestFixture.createAsync(builder, client);
        var id = new ContactId("completion");
        fixture.givenCommands(new Register(id, "first"))
                .whenCommand(new Change(id, "first")).expectExceptionalResult(TechnicalException.class);
        var app = fixture.getFluxzero();
        String original = key(app, COMMAND);
        client.assertReleased(app);
        fixture.whenCommand(new Reject(id, "sentinel")).expectExceptionalResult(IllegalCommandException.class);
        client.assertReleased(app);
        assertNull(app.keyValueStore().get(original));
    }

    @ParameterizedTest
    @ValueSource(strings = {"publication", "callback", "registered", "rejection"})
    void technicalFailureBehindAFinalFunctionalRejectionReleasesUnusedInput(String stage) throws Exception {
        var client = new ObservingClient();
        var fixture = TestFixture.createAsync(enabled().addHandlerInterceptor((next, invoker) -> m -> {
            var result = next.apply(m);
            if (m.getPayloadClass() == Change.class) {
                var rejection = new IllegalCommandException("Rejected");
                var technical = new IllegalStateException("Technical failure");
                if (stage.equals("rejection")) {
                    Invocation.validateOnHandlerCompletion(() -> { throw rejection; });
                    Invocation.whenHandlerCompletes((value, error) -> {
                        if (error != null) {
                            AsyncCompletionScope.register(CompletableFuture.failedFuture(technical));
                            throw new IllegalCommandException("Rejected again");
                        }
                    });
                } else if (stage.equals("publication")) {
                    Invocation.awaitBeforeResultPublication(m, CompletableFuture.failedFuture(rejection));
                    Invocation.awaitBeforeResultPublication(m, CompletableFuture.failedFuture(technical));
                } else {
                    Invocation.whenHandlerCompletes((value, error) -> {
                        if (error != null) { return; }
                        if (stage.equals("callback")) {
                            AsyncCompletionScope.register(CompletableFuture.failedFuture(technical));
                            throw rejection;
                        }
                        AsyncCompletionScope.register(CompletableFuture.failedFuture(rejection));
                        AsyncCompletionScope.register(CompletableFuture.failedFuture(technical));
                    });
                }
            }
            return result;
        }, COMMAND), client);
        var id = new ContactId(stage);
        fixture.givenCommands(new Register(id, "first"))
                .whenCommand(new Change(id, "first")).expectExceptionalResult(IllegalCommandException.class);
        var app = fixture.getFluxzero();
        String original = key(app, COMMAND);
        client.assertReleased(app);
        fixture.whenCommand(new Reject(id, "sentinel")).expectExceptionalResult(IllegalCommandException.class);
        client.assertReleased(app);
        assertNull(app.keyValueStore().get(original));
    }

    @Test
    void localHandlerNeedsNoStorageNegotiation() {
        var client = new LocalClient(null) {
            @Override
            protected KeyValueClient createKeyValueClient() {
                return new InMemoryKeyValueStore() {
                    @Override public boolean supportsProtectedValueErasure() {
                        throw new IllegalStateException("Offline");
                    }
                };
            }
        };
        try (var app = enabled().build(client)) {
            app.commandGateway().registerHandler(new OfflineHandler());
            assertEquals("secret", app.commandGateway().sendAndWait(new Offline("secret")));
            assertEquals("empty", app.commandGateway().sendAndWait(new Offline(null)));
            app.commandGateway().registerHandler(Contact.class);
            app.commandGateway().setSelfHandlerFilter(HandlerFilter.ALWAYS_HANDLE);
            var id = new ContactId("empty");
            app.execute(fc -> fc.commandGateway().sendAndWait(new Register(id, null)));
            assertNotNull(app.modelRepository().load(id, Contact.class).get());
        }
    }

    private record Offline(@ProtectData String secret) {}

    @LocalHandler(logMessage = false)
    private static class OfflineHandler {
        @HandleCommand String handle(Offline command) { return command.secret == null ? "empty" : command.secret; }
    }

    @Test
    void deletionIdBindsTheTargetAndPlan() {
        var a = new ContactId("a");
        var b = new ContactId("b");
        var app = TestFixture.createAsync(enabled()).givenCommands(new Register(a, "first"), new Register(b, "second"))
                .getFluxzero();
        var repo = app.modelRepository();
        var second = key(app, EVENT);
        var plan = repo.planDeletion(a, ModelDeletionCascade.DESCENDANTS, true);
        assertFalse(repo.deleteModel("plan", plan).join().isDuplicate());
        assertTrue(repo.deleteModel("plan", plan).join().isDuplicate());
        var changed = spy(plan);
        doReturn("changed").when(changed).getFingerprint();
        assertThrows(CompletionException.class, () -> repo.deleteModel("plan", changed).join());
        assertFalse(repo.deleteModel("direct", "missing", ModelDeletionCascade.NONE, true).join().isDuplicate());
        assertThrows(CompletionException.class, () -> repo.deleteModel("direct", b, ModelDeletionCascade.NONE, true).join());
        assertEquals("second", app.keyValueStore().get(second));
    }

    @Test
    void supportReflectsTheBoundStoreIncludingLazyLocalClients() throws Exception {
        var client = LocalClient.newInstance();
        try (var direct = new InMemoryEventStore(); var local = new LocalEventStoreClient(null)) {
            assertFalse(direct.supportsProtectedValueErasure());
            assertFalse(local.supportsProtectedValueErasure());
            direct.configureProtectedValues(new InMemoryKeyValueStore());
            local.getMessageStore().configureProtectedValues(new InMemoryKeyValueStore());
            assertTrue(direct.supportsProtectedValueErasure());
            assertTrue(local.supportsProtectedValueErasure());
            assertTrue(client.getEventStoreClient().supportsProtectedValueErasure());
        } finally {
            client.shutDown();
        }
    }

    @Test
    void handlerMetadataReplacementDoesNotDetachCommitObservation() throws Exception {
        var client = new ObservingClient();
        var fixture = TestFixture.createAsync(enabled().addHandlerInterceptor((next, invoker) -> m ->
                next.apply(m.getPayloadClass() == Change.class
                                   ? m.withMetadata(m.getMetadata().without("$protectedData")) : m), COMMAND), client);
        var id = new ContactId("metadata");
        fixture.givenCommands(new Register(id, "first")).whenCommand(new Change(id, "first")).expectSuccessfulResult();
        var app = fixture.getFluxzero();
        String change = key(app, COMMAND);
        fixture.whenCommand(new Reject(id, "sentinel")).expectExceptionalResult(IllegalCommandException.class);
        assertEquals(List.of(change), client.released.poll(3, TimeUnit.SECONDS));
        client.assertReleased(app);
        assertNull(app.keyValueStore().get(change));
    }

    @Test
    void metadataUpcastCannotHideUnusedOriginalKeys() throws Exception {
        var client = new ObservingClient();
        var fixture = TestFixture.createAsync(enabled(), client).registerCasters(new RemoveCode());
        var id = new ContactId("upcast");
        fixture.givenCommands(new Register(id, "first"))
                .whenCommand(new VerifyChange(id, "first", "secret")).expectSuccessfulResult();
        var app = fixture.getFluxzero();
        var original = client.getTrackingClient(COMMAND).readFromIndex(0L, 10).getLast();
        Map<?, ?> fields = original.getMetadata().get("$protectedData", Map.class);
        fixture.whenCommand(new Reject(id, "sentinel")).expectExceptionalResult(IllegalCommandException.class);
        assertEquals(Set.copyOf(fields.values()), Set.copyOf(client.released.poll(3, TimeUnit.SECONDS)));
        client.assertReleased(app);
        assertNull(app.keyValueStore().get((String) fields.get("code")));
        assertEquals("first", app.keyValueStore().get(key(app, EVENT)));
    }

    private static class RemoveCode {
        @Upcast(type = "io.fluxzero.sdk.publishing.dataprotection.ProtectedValueErasureTest$VerifyChange", revision = 0)
        public Metadata change(Metadata metadata) {
            var fields = metadata.get("$protectedData", Map.class);
            return metadata.with("$protectedData", Map.of("email", fields.get("email")));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"interceptor", "interceptor, checked", "write"})
    void abortedPreparationReleasesNewCopiesAndRetryUsesLiveKeys(String failure) {
        boolean partialWrite = failure.equals("write");
        var client = new ObservingClient();
        if (partialWrite) { client.failWrite = 2; }
        var intercepts = new AtomicInteger();
        var builder = enabled().addDispatchInterceptor(new DispatchInterceptor() {
            @Override public Message interceptDispatch(Message m, MessageType type, String topic) { return m; }

            @Override
            public SerializedMessage modifySerializedMessage(SerializedMessage serialized, Message message,
                                                             MessageType type, String topic) {
                if (!partialWrite && intercepts.incrementAndGet() == 1) {
                    assertTrue(serialized.metadataContainsKey("$protectedData"));
                    ObjectUtils.forceThrow(failure.endsWith("checked")
                            ? new ExecutionException(new IOException("Failed read"))
                            : new IllegalCommandException("Not publishable"));
                }
                return serialized;
            }
        }, EVENT);
        var id = new ContactId("abort");
        var message = new Message(new PairRegister(id, "first", "secret"));
        try (var app = builder.build(client)) {
            assertThrows(RuntimeException.class, () -> app.execute(fc -> fc.executeModelCommit(message).join()));
            assertTrue(client.getTrackingClient(EVENT).readFromIndex(0L, 10).isEmpty());
            assertEquals(partialWrite ? 1 : 2, client.stored.size());
            client.stored.forEach(key -> assertNull(app.keyValueStore().get(key)));
            app.execute(fc -> fc.executeModelCommit(message).join());
            assertEquals("first", app.keyValueStore().get(key(app, EVENT)));
            app.modelRepository().deleteModel(id, ModelDeletionCascade.NONE, true).join();
            client.stored.forEach(key -> assertNull(app.keyValueStore().get(key)));
        }
    }

    private record PairRegister(ContactId id, @ProtectData String email, @ProtectData String name) {
        @Apply Contact create() { return new Contact(id, email); }
    }

    private static String key(Fluxzero app, MessageType type) {
        var message = app.client().getTrackingClient(type).readFromIndex(0L, 10).getLast();
        return (String) message.getMetadata().get("$protectedData", Map.class).get("email");
    }

    private static class ObservingClient extends LocalClient {
        private volatile boolean failRelease;
        private volatile CompletableFuture<Void> releaseResponse;
        private int failWrite;
        private final LinkedBlockingQueue<String> stored = new LinkedBlockingQueue<>();
        private final LinkedBlockingQueue<List<String>> released = new LinkedBlockingQueue<>();

        private final java.util.concurrent.atomic.AtomicBoolean failRead = new java.util.concurrent.atomic.AtomicBoolean();

        ObservingClient() { super(null); }

        @Override
        protected KeyValueClient createKeyValueClient() {
            var values = new InMemoryKeyValueStore() {
                @Override
                public CompletableFuture<Void> putProtectedValue(String owner, String key, Data<byte[]> value) {
                    if (failWrite > 0 && --failWrite == 0) {
                        return CompletableFuture.failedFuture(new IllegalStateException("Write refused"));
                    }
                    stored.add(key);
                    return super.putProtectedValue(owner, key, value);
                }

                @Override
                public Data<byte[]> getValue(String key) {
                    if (failRead.getAndSet(false)) { throw new IllegalStateException("Temporary read failure"); }
                    return super.getValue(key);
                }

                @Override
                public CompletableFuture<Void> releaseProtectedValues(String owner, List<String> keys) {
                    if (failRelease) {
                        failRelease = false;
                        return AsyncCompletionScope.register(CompletableFuture.failedFuture(
                                new IllegalStateException("Release failed")));
                    }
                    var response = releaseResponse;
                    var release = super.releaseProtectedValues(owner, keys).thenRun(() -> released.add(keys));
                    return response == null ? release : release.thenCompose(ignored -> response);
                }
            };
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

    @LocalOnly
    private record LocalRegister(ContactId id, @ProtectData String email) {
        @Apply Contact create() { return new Contact(id, email); }
    }

    private record Append(ContactId id, @ProtectData String email) {
        @Apply Contact update(Contact current) { return new Contact(id, current.email + email); }
    }

    @DropProtectedData(disabled = true)
    private record KeepInput(ContactId id, @ProtectData String email) {
        @Apply Contact update(@jakarta.annotation.Nullable Contact current) { return new Contact(id, email); }
    }

    @DropProtectedData
    private record LastInput(ContactId id, @ProtectData String email) {
        @Apply Contact update(Contact current) { return new Contact(id, email); }
    }

    private record Register(ContactId id, @ProtectData String email) {
        @Apply Contact create() { return new Contact(id, email); }
    }

    private record Verified(ContactId id, @ProtectData String email, @ProtectData String code) {
        @InterceptApply Verified verify() { return new Verified(id, email, null); }
        @Apply Contact create() { return new Contact(id, email); }
    }

    private record Reevaluate(ContactId id, @ProtectData String email, @ProtectData String code) {
        @Apply(eventPublication = EventPublication.ALWAYS)
        Contact update(Contact current) { return new Contact(id, email); }
    }

    private record VerifyChange(ContactId id, @ProtectData String email, @ProtectData String code) {
        @InterceptApply VerifyChange verify() { return new VerifyChange(id, email, null); }
        @Apply Contact update(Contact current) { return new Contact(id, email); }
    }

    private record Change(ContactId id, @ProtectData @NotBlank String email) {
        @Apply Contact update(Contact current) { return new Contact(id, email); }
    }

    private record ConcurrentChange(ContactId id, @ProtectData String email) {
        private static final ThreadLocal<CountDownLatch> bothApplying = new ThreadLocal<>();

        @InterceptApply ConcurrentChange normalize() {
            return new ConcurrentChange(id, email.toLowerCase(java.util.Locale.ROOT));
        }

        @Apply Contact update(Contact current) throws InterruptedException {
            CountDownLatch barrier = bothApplying.get();
            if (barrier != null) {
                barrier.countDown();
                assertTrue(barrier.await(5, TimeUnit.SECONDS));
            }
            return new Contact(id, email);
        }
    }

    private record SplitChange(ContactId id, @ProtectData String email) {}

    private static class SplitUpcaster {
        @Upcast(type = "io.fluxzero.sdk.publishing.dataprotection.ProtectedValueErasureTest$SplitChange", revision = 0)
        public Stream<Data<JsonNode>> split(Data<JsonNode> input) {
            return Stream.of(new Data<>(input.getValue(), Change.class.getName(), 0, input.getFormat()),
                             new Data<>(input.getValue(), Fail.class.getName(), 0, input.getFormat()));
        }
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
