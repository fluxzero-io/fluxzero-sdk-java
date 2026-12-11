/*
 * Copyright (c) Fluxzero IP or its affiliates. All Rights Reserved.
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
 *
 */

package io.fluxzero.sdk.persisting.eventsourcing;

import io.fluxzero.common.ConsistentHashing;
import io.fluxzero.common.MessageType;
import io.fluxzero.common.api.Metadata;
import io.fluxzero.common.api.SerializedMessage;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.MockException;
import io.fluxzero.sdk.common.Message;
import io.fluxzero.sdk.common.Nullable;
import io.fluxzero.sdk.configuration.DefaultFluxzero;
import io.fluxzero.sdk.modeling.Aggregate;
import io.fluxzero.sdk.modeling.AggregateEventRouting;
import io.fluxzero.sdk.modeling.Entity;
import io.fluxzero.sdk.modeling.EntityId;
import io.fluxzero.sdk.modeling.EventPublicationStrategy;
import io.fluxzero.sdk.modeling.Id;
import io.fluxzero.sdk.persisting.eventsourcing.client.EventStoreClient;
import io.fluxzero.sdk.publishing.DispatchInterceptor;
import io.fluxzero.sdk.publishing.dataprotection.ProtectData;
import io.fluxzero.sdk.publishing.routing.RoutingKey;
import io.fluxzero.sdk.test.TestFixture;
import io.fluxzero.sdk.tracking.handling.HandleCommand;
import io.fluxzero.sdk.tracking.handling.HandleEvent;
import io.fluxzero.sdk.tracking.handling.HandleQuery;
import io.fluxzero.sdk.tracking.handling.authentication.FixedUserProvider;
import io.fluxzero.sdk.tracking.handling.authentication.MockUser;
import io.fluxzero.sdk.tracking.handling.authentication.User;
import jakarta.validation.constraints.NotNull;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.NoArgsConstructor;
import lombok.Value;
import lombok.extern.slf4j.Slf4j;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import static io.fluxzero.sdk.Fluxzero.loadAggregate;
import static io.fluxzero.sdk.modeling.EventPublication.ALWAYS;
import static io.fluxzero.sdk.modeling.EventPublication.IF_MODIFIED;
import static io.fluxzero.sdk.modeling.EventPublication.NEVER;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@Slf4j
class EventSourcingRepositoryTest {

    static final TestModelId aggregateId = new TestModelId("test");

    @Nested
    class Normal {
        private final TestFixture testFixture =
                TestFixture.create(DefaultFluxzero.builder().disableAutomaticAggregateCaching(), new Handler())
                        .spy();
        private final EventStoreClient eventStoreClient = testFixture.getFluxzero().client().getEventStoreClient();

        @Test
        void testUpdateBeforeCreateIsAllowedButDoesNothing() {
            testFixture.whenCommand(new UpdateModel()).expectEvents(new UpdateModel()).expectSuccessfulResult();
        }

        @Test
        void testLoadingFromEventStore() {
            testFixture.givenCommands(new CreateModel(), new UpdateModel())
                    .whenQuery(new GetModel())
                    .expectResult(new TestModel(Arrays.asList(new CreateModel(), new UpdateModel()), Metadata.empty()))
                    .expectThat(fc -> verifyNoInteractions(eventStoreClient));
        }

        @Test
        void testLoadingFromEventStoreAfterClearingCache() {
            testFixture.givenCommands(new CreateModel(), new UpdateModel())
                    .given(fc -> fc.cache().clear())
                    .whenQuery(new GetModel())
                    .expectResult(new TestModel(Arrays.asList(new CreateModel(), new UpdateModel()), Metadata.empty()))
                    .expectThat(
                            fc -> verify(eventStoreClient).getEvents(eq(aggregateId.toString()), anyLong(), anyInt()));
        }

        @Test
        void testModelIsLoadedFromCacheWhenPossible() {
            testFixture.givenCommands(new CreateModel(), new UpdateModel())
                    .given(fc -> fc.queryGateway().sendAndWait(new GetModel()))
                    .whenQuery(new GetModel())
                    .expectResult(new TestModel(Arrays.asList(new CreateModel(), new UpdateModel()), Metadata.empty()))
                    .expectThat(fc -> verifyNoInteractions(eventStoreClient));
        }

        @Test
        void testApplyEventsWithMetadata() {
            Metadata metaData = Metadata.of("foo", "bar");
            testFixture.givenCommands(new Message(new CreateModelWithMetadata(), metaData))
                    .whenQuery(new GetModel())
                    .<TestModel>expectResult()
                    .expectResult(r -> r.metadata.entrySet().containsAll(metaData.entrySet()));
        }

        @Test
        void applySeesDispatchInterceptedMetadataDuringApplyAndReplay() {
            TestFixture.create(DefaultFluxzero.builder()
                                       .disableAutomaticAggregateCaching()
                                       .addDispatchInterceptor((message, messageType, topic) ->
                                                                       message.withMetadata(
                                                                               message.getMetadata().with(
                                                                                       "dispatch", "intercepted")),
                                                               MessageType.EVENT),
                               new Handler())
                    .whenCommand(new CreateModelWithMetadata())
                    .andThen()
                    .whenQuery(new GetModel())
                    .<TestModel>expectResult()
                    .expectResult(r -> r.metadata.entrySet()
                            .containsAll(Metadata.of("dispatch", "intercepted").entrySet()))
                    .andThen()
                    .given(fc -> fc.cache().clear())
                    .whenQuery(new GetModel())
                    .<TestModel>expectResult()
                    .expectResult(r -> r.metadata.entrySet()
                            .containsAll(Metadata.of("dispatch", "intercepted").entrySet()));
        }

        @Test
        void applySeesUserDuringApplyAndReplay() {
            TestFixture.create(DefaultFluxzero.builder()
                                       .disableAutomaticAggregateCaching()
                                       .registerUserProvider(new FixedUserProvider(new MockUser("apply"))),
                               new UserAwareHandler())
                    .whenCommand(new RecordUser())
                    .andThen()
                    .given(fc -> fc.cache().clear())
                    .whenApplying(fc -> loadAggregate("user-aware", UserAwareAggregate.class).get())
                    .<UserAwareAggregate>expectResult()
                    .expectResult(r -> r.users.equals(List.of("mockUser")));
        }

        @Test
        void notNullProtectedDataIsValidatedBeforeDispatchInterceptionAndApplySeesSanitizedEvent() {
            TestFixture.create(DefaultFluxzero.builder().disableAutomaticAggregateCaching(),
                               new ProtectedDataHandler())
                    .withProperty(TestFixture.RESTORE_PROTECTED_DATA_PROPERTY, false)
                    .whenCommand(new ProtectedDataEvent("top-secret"))
                    .expectEvents(new ProtectedDataEvent(null))
                    .andThen()
                    .whenApplying(fc -> loadAggregate("protected-data", ProtectedDataAggregate.class).get())
                    .<ProtectedDataAggregate>expectResult()
                    .expectResult(r -> r.values.size() == 1 && r.values.getFirst() == null);
        }

        @Test
        void dispatchBlockedEventIsNotApplied() {
            TestFixture.create(DefaultFluxzero.builder()
                                       .disableAutomaticAggregateCaching()
                                       .addDispatchInterceptor((message, messageType, topic) ->
                                                                       message.getPayload() instanceof UpdateModel
                                                                               ? null : message,
                                                               MessageType.EVENT),
                               new Handler())
                    .givenCommands(new CreateModel(), new UpdateModel())
                    .whenQuery(new GetModel())
                    .expectResult(new TestModel(List.of(new CreateModel()), Metadata.empty()));
        }

        @Test
        void testEventsGetStoredWhenHandlingEnds() {
            testFixture.whenCommand(new CreateModel())
                    .expectThat(fc -> verify(eventStoreClient)
                            .storeEvents(eq(aggregateId.toString()), anyList(),
                                         eq(false)));
        }

        @Test
        void testEventsDoNotGetStoredWhenHandlerTriggersException() {
            testFixture
                    .whenCommand(new FailToCreateModel())
                    .expectExceptionalResult(MockException.class)
                    .expectThat(fc -> assertEquals(0, eventStoreClient.getEvents(aggregateId.toString(), -1L).count()));
        }

        @Test
        void testApplyingUnknownEventsAllowedIfModelExists() {
            testFixture.givenCommands(new CreateModel())
                    .whenCommand(new ApplyNonsense())
                    .expectSuccessfulResult()
                    .expectThat(fc -> verify(eventStoreClient)
                            .storeEvents(eq(aggregateId.toString()), anyList(),
                                         eq(false)));
        }

        @SuppressWarnings("unchecked")
        @Test
        void testSkippedSequenceNumbers() {
            testFixture.givenCommands(new CreateModel())
                    .given(fc -> fc.cache().clear())
                    .whenExecuting(fc -> {
                        when(eventStoreClient.getEvents(anyString(), anyLong())).thenAnswer(invocation -> {
                            AggregateEventStream<SerializedMessage> result =
                                    (AggregateEventStream<SerializedMessage>) invocation.callRealMethod();
                            return new AggregateEventStream<>(result.getEventStream(), result.getAggregateId(),
                                                              () -> 10L);
                        });
                        fc.commandGateway().sendAndForget(new UpdateModel());
                    })
                    .expectThat(fc -> verify(eventStoreClient).storeEvents(anyString(), anyList(),
                                                                           eq(false)));
        }

        @Test
        void testApplyEventsDuringApply() {
            testFixture.givenCommands(new CreateModel())
                    .whenCommand(new ApplyWhileApplying())
                    .expectOnlyEvents(new ApplyWhileApplying(), new UpdateModel())
                    .expectTrue(fc -> {
                        TestModel testModel = loadAggregate(aggregateId).get();
                        return testModel.events.equals(List.of(
                                new CreateModel(), new ApplyWhileApplying(), new UpdateModel()));
                    });
        }

        @Test
        void testApplyEventsDuringApplyIsIgnoredDuringReplay() {
            testFixture.givenCommands(new CreateModel(), new ApplyWhileApplying())
                    .given(fc -> fc.cache().clear())
                    .whenExecuting(fc -> loadAggregate(aggregateId))
                    .expectThat(fc -> verify(eventStoreClient, never()).storeEvents(anyString(), anyList(),
                                                                                    eq(false)));
        }

        @Test
        void testRollbackAllAppliedEventsAfterException() {
            testFixture.whenCommand(new FailsAfterApply())
                    .expectThat(fc -> verify(eventStoreClient, never()).storeEvents(anyString(), anyList(),
                                                                                    eq(false)))
                    .expectTrue(fc -> fc.eventStore().getEvents(aggregateId).findAny().isEmpty());
        }

        @Test
        void testRollbackAllAppliedEventsAfterException_async() {
            TestFixture.createAsync(new Handler())
                    .whenCommand(new FailsAfterApply())
                    .expectThat(fc -> verify(eventStoreClient, never()).storeEvents(anyString(), anyList(),
                                                                                    eq(false)))
                    .expectTrue(fc -> fc.eventStore().getEvents(aggregateId).findAny().isEmpty());
        }

        @Test
        void applyEventsWithoutLoadingAggregateUpdatesCache() {
            testFixture.givenCommands(new CreateModel())
                    .givenAppliedEvents(aggregateId, TestModel.class, new UpdateModel())
                    .whenQuery(new GetModel())
                    .expectResult(new TestModel(Arrays.asList(new CreateModel(), new UpdateModel()), Metadata.empty()));
        }

        @Test
        void applyMultipleEventsOutsideHandler() {
            testFixture.givenCommands(new CreateModel())
                    .givenAppliedEvents(aggregateId, new UpdateModel(), new UpdateModel())
                    .whenQuery(new GetModel())
                    .expectResult(new TestModel(Arrays.asList(new CreateModel(), new UpdateModel(), new UpdateModel()),
                                                Metadata.empty()));
        }

        private class Handler {
            @HandleCommand
            void handle(Object command, Metadata metadata) {
                loadAggregate(aggregateId).assertLegal(command).apply(command, metadata);
            }

            @HandleCommand
            void handle(FailsAfterApply command, Metadata metadata) {
                loadAggregate(aggregateId).assertLegal(command).apply(command, metadata);
                throw new MockException();
            }

            @HandleQuery
            TestModel handle(GetModel query) {
                return loadAggregate(aggregateId).get();
            }

            @HandleQuery
            TestModel handle(ApplyInQuery query) {
                Entity<TestModel> testModelAggregateRoot = loadAggregate(aggregateId);
                Entity<TestModel> testModelAggregateRoot1 = testModelAggregateRoot.apply(query);
                return testModelAggregateRoot1.get();
            }

            @HandleCommand
            void handle(ApplyNonsense command) {
                loadAggregate(aggregateId).apply("nonsense");
            }

        }

        private class UserAwareHandler {
            @HandleCommand
            void handle(RecordUser command) {
                loadAggregate("user-aware", UserAwareAggregate.class).apply(command);
            }
        }

        private class ProtectedDataHandler {
            @HandleCommand
            void handle(ProtectedDataEvent command) {
                loadAggregate("protected-data", ProtectedDataAggregate.class).assertAndApply(command);
            }
        }
    }

    @Nested
    class AggregateEventRoutingTests {

        private static final String aggregateId = "routed-aggregate";
        private static final String eventRoutingKey = "message-routing-key";

        @Test
        void defaultAggregateEventRoutingUsesMessageRoutingKey() {
            TestFixture.create(new AggregateEventRoutingHandler(MessageRoutedAggregate.class))
                    .whenCommand(new ApplyRoutedAggregateEvent(aggregateId, eventRoutingKey))
                    .expectThat(fc -> assertStoredSegment(fc, aggregateId, eventRoutingKey));
        }

        @Test
        void aggregateIdEventRoutingUsesAggregateId() {
            TestFixture.create(new AggregateEventRoutingHandler(AggregateIdRoutedAggregate.class))
                    .whenCommand(new ApplyRoutedAggregateEvent(aggregateId, eventRoutingKey))
                    .expectThat(fc -> assertStoredSegment(fc, aggregateId, aggregateId));
        }

        @Test
        void aggregateIdEventRoutingSetsSegmentBeforeSerializedDispatchInterceptors() {
            AtomicReference<Integer> observedSegment = new AtomicReference<>();
            TestFixture.create(DefaultFluxzero.builder()
                                       .addDispatchInterceptor(new DispatchInterceptor() {
                                           @Override
                                           public Message interceptDispatch(Message message, MessageType messageType,
                                                                            String topic) {
                                               return message;
                                           }

                                           @Override
                                           public SerializedMessage modifySerializedMessage(
                                                   SerializedMessage serializedMessage, Message message,
                                                   MessageType messageType, String topic) {
                                               observedSegment.set(serializedMessage.getSegment());
                                               return serializedMessage;
                                           }
                                       }, MessageType.EVENT),
                               new AggregateEventRoutingHandler(AggregateIdRoutedAggregate.class))
                    .whenCommand(new ApplyRoutedAggregateEvent(aggregateId, eventRoutingKey))
                    .expectThat(fc -> assertEquals(
                            ConsistentHashing.computeSegment(aggregateId), observedSegment.get()));
        }

        @Test
        void applyEventRoutingCanUseAggregateId() {
            TestFixture.create(new AggregateEventRoutingHandler(MessageRoutedAggregateWithApplyOverride.class))
                    .whenCommand(new ApplyRoutedAggregateEvent(aggregateId, eventRoutingKey))
                    .expectThat(fc -> assertStoredSegment(fc, aggregateId, aggregateId));
        }

        @Test
        void applyEventRoutingCanUseMessageRoutingKey() {
            TestFixture.create(new AggregateEventRoutingHandler(AggregateIdRoutedAggregateWithApplyOverride.class))
                    .whenCommand(new ApplyRoutedAggregateEvent(aggregateId, eventRoutingKey))
                    .expectThat(fc -> assertStoredSegment(fc, aggregateId, eventRoutingKey));
        }

        private static void assertStoredSegment(Fluxzero fc, String aggregateId, String routingKey) {
            assertEquals(ConsistentHashing.computeSegment(routingKey),
                         fc.client().getEventStoreClient().getEvents(aggregateId, -1L)
                                 .findFirst().orElseThrow().getSegment());
        }
    }

    @Nested
    class EventPublicationTests {

        final TestFixture testFixture = TestFixture.create();

        @Test
        void publishIfModified_newAggregate() {
            testFixture.whenCommand(new SelfApplyingCommand(PublishIfModifiedModel.class))
                    .expectEvents(SelfApplyingCommand.class);
        }

        @Test
        void publishIfModified_unmodified() {
            var command = new SelfApplyingCommand(PublishIfModifiedModel.class);
            testFixture.givenCommands(command).whenCommand(command).expectNoEvents();
        }

        @Test
        void publishIfModified_modified() {
            SelfApplyingCommand a = new SelfApplyingCommand(PublishIfModifiedModel.class);
            SelfApplyingCommand b = new SelfApplyingCommand(PublishIfModifiedModel.class);
            assertNotEquals(a, b);
            testFixture.givenCommands(a).whenCommand(b).expectEvents(b);
        }

        @Test
        void publishAlways_newAggregate() {
            testFixture.whenCommand(new SelfApplyingCommand(PublishAlwaysModel.class))
                    .expectEvents(SelfApplyingCommand.class);
        }

        @Test
        void publishAlways_unmodified() {
            var command = new SelfApplyingCommand(PublishAlwaysModel.class);
            testFixture.givenCommands(command).whenCommand(command).expectEvents(SelfApplyingCommand.class);
        }

        @Test
        void publishAlways_modified() {
            SelfApplyingCommand a = new SelfApplyingCommand(PublishIfModifiedModel.class);
            SelfApplyingCommand b = new SelfApplyingCommand(PublishIfModifiedModel.class);
            testFixture.givenCommands(a).whenCommand(b).expectEvents(b);
        }

        @Test
        void publishNever_newAggregate() {
            testFixture.whenCommand(new SelfApplyingCommand(PublishNeverModel.class))
                    .expectNoEvents();
        }

        @Test
        void publishNever_unmodified() {
            var command = new SelfApplyingCommand(PublishNeverModel.class);
            testFixture.givenCommands(command).whenCommand(command).expectNoEvents();
        }

        @Test
        void publishNever_modified() {
            SelfApplyingCommand a = new SelfApplyingCommand(PublishNeverModel.class);
            SelfApplyingCommand b = new SelfApplyingCommand(PublishNeverModel.class);
            testFixture.givenCommands(a).whenCommand(b).expectNoEvents();
        }

        @Test
        void publishNeverIsNotBlockedByDispatchInterceptor() {
            var command = new SelfApplyingCommand(PublishNeverModel.class);
            TestFixture.create(DefaultFluxzero.builder()
                                       .addDispatchInterceptor((message, messageType, topic) -> null,
                                                               MessageType.EVENT))
                    .whenCommand(command)
                    .expectNoEvents()
                    .expectTrue(fc -> command.equals(loadAggregate("test", PublishNeverModel.class).get().event()));
        }

        @Test
        void publishNeverToAlways_newAggregate() {
            var a = new SelfApplyingCommand(PublishNeverOverwrittenModel.class);
            testFixture.whenCommand(a).expectEvents(a);
        }
    }

    @Nested
    class DepthTests {
        final TestFixture testFixture = TestFixture.create().spy();

        @Test
        void reloadLazilyAfterDepth() {
            SelfApplyingCommand command = new SelfApplyingCommand(ZeroDepthModel.class);
            testFixture.givenCommands(command, command, command)
                    .whenApplying(fc -> {
                        Entity<Object> test = Fluxzero.loadEntity("test");
                        return test.previous().get();
                    }).expectNonNullResult()
                    .expectThat(fc -> verify(fc.client().getEventStoreClient()).getEvents("test", 0L, 1));
        }

        @Test
        void dontReloadOnCheckpoint() {
            SelfApplyingCommand command = new SelfApplyingCommand(CheckpointModel.class);
            testFixture.givenCommands(command, command, command, command, command)
                    .whenApplying(fc -> {
                        Entity<Object> test = Fluxzero.loadEntity("test");
                        return test.previous().get();
                    }).expectNonNullResult()
                    .expectThat(
                            fc -> verify(fc.client().getEventStoreClient(), never()).getEvents(eq("test"), anyLong(),
                                                                                               anyInt()));
        }

        @Test
        void reloadBeforeCheckpoint() {
            SelfApplyingCommand command = new SelfApplyingCommand(CheckpointModel.class);
            testFixture.givenCommands(command, command, command, command, command)
                    .whenApplying(fc -> {
                        Entity<Object> test = Fluxzero.loadEntity("test");
                        return test.previous().previous().get();
                    }).expectNonNullResult()
                    .expectThat(fc -> verify(fc.client().getEventStoreClient()).getEvents("test", 0L, 2));
        }
    }

    @Aggregate(eventPublication = IF_MODIFIED)
    record PublishIfModifiedModel(Object event) {

        @Apply
        static PublishIfModifiedModel create(Object event) {
            return new PublishIfModifiedModel(event);
        }

        @Apply
        PublishIfModifiedModel apply(Object event) {
            return new PublishIfModifiedModel(event);
        }
    }

    @Aggregate(eventPublication = ALWAYS)
    record PublishAlwaysModel(Object event) {
        @Apply
        PublishAlwaysModel {
        }
    }

    @Aggregate(eventPublication = NEVER)
    record PublishNeverModel(Object event) {
        @Apply
        PublishNeverModel {
        }
    }

    @Aggregate(eventPublication = NEVER)
    record PublishNeverOverwrittenModel(Object event) {
        @Apply(eventPublication = IF_MODIFIED)
        PublishNeverOverwrittenModel {
        }
    }

    @Aggregate(cachingDepth = 0)
    record ZeroDepthModel(Object event) {
        @Apply
        ZeroDepthModel {
        }
    }

    @Aggregate(cachingDepth = 0, checkpointPeriod = 3)
    record CheckpointModel(Object event) {
        @Apply
        CheckpointModel {
        }
    }

    @Nested
    class PublicationStrategyTests {

        final TestFixture testFixture = TestFixture.create().spy();

        @Test
        void storeOnly() {
            testFixture
                    .registerHandlers(new Object() {
                        @HandleEvent
                        void handle(Object event) {
                            throw new MockException();
                        }
                    })
                    .whenCommand(new SelfApplyingCommand(StoreOnlyModel.class)).expectNoErrors()
                    .expectThat(
                            fc -> verify(fc.client().getEventStoreClient()).storeEvents(any(), anyList(), eq(true)));
        }

        @Test
        void publishOnly() {
            testFixture
                    .registerHandlers(new Object() {
                        @HandleEvent
                        void handle(Object event) {
                            Fluxzero.publishMetrics("success");
                        }
                    })
                    .whenCommand(new SelfApplyingCommand(PublishOnlyModel.class))
                    .expectMetrics("success")
                    .expectThat(fc -> verify(fc.client().getGatewayClient(MessageType.EVENT)).append(any(), any()))
                    .expectThat(fc -> verify(fc.client().getEventStoreClient(), never()).storeEvents(any(), anyList(),
                                                                                                     anyBoolean()))
                    .expectThat(fc -> assertTrue(loadAggregate("test", PublishOnlyModel.class).isEmpty()));
        }

        @Test
        void publishOnlyDocumentBackedUpdatesState() {
            testFixture
                    .registerHandlers(new Object() {
                        @HandleEvent
                        void handle(Object event) {
                            Fluxzero.publishMetrics("success");
                        }
                    })
                    .whenCommand(new SelfApplyingCommand(PublishOnlyDocumentModel.class))
                    .expectMetrics("success")
                    .expectThat(fc -> verify(fc.client().getGatewayClient(MessageType.EVENT)).append(any(), any()))
                    .expectThat(fc -> verify(fc.client().getEventStoreClient(), never()).storeEvents(any(), anyList(),
                                                                                                     anyBoolean()))
                    .expectThat(fc -> assertTrue(loadAggregate("test", PublishOnlyDocumentModel.class).isPresent()));
        }

    }

    @Aggregate(publicationStrategy = EventPublicationStrategy.STORE_ONLY)
    record StoreOnlyModel(Object event) {
        @Apply
        StoreOnlyModel {
        }
    }

    @Aggregate(publicationStrategy = EventPublicationStrategy.PUBLISH_ONLY)
    record PublishOnlyModel(Object event) {
        @Apply
        PublishOnlyModel {
        }
    }

    @Aggregate(eventSourced = false, cached = false, searchable = true,
            publicationStrategy = EventPublicationStrategy.PUBLISH_ONLY)
    record PublishOnlyDocumentModel(Object event) {
        @Apply
        PublishOnlyDocumentModel {
        }
    }

    @Aggregate(cached = true)
    @lombok.Data
    @NoArgsConstructor
    @AllArgsConstructor
    static class TestModel {
        List<Object> events = new ArrayList<>();
        Metadata metadata = Metadata.empty();

        @Apply
        public TestModel(CreateModel command) {
            events.add(command);
        }


        @Apply
        public TestModel(FailToCreateModel command) {
            throw new MockException();
        }

        @Apply
        public TestModel(CreateModelWithMetadata event, Metadata metadata) {
            this.metadata = this.metadata.with(metadata);
            events.add(event);
        }

        @Apply
        void handle(UpdateModel event) {
            events.add(event);
        }

        @Apply
        void handle(ApplyWhileApplying event) {
            Fluxzero.loadEntity(aggregateId).apply(new UpdateModel());
            events.add(event);
        }
    }

    static class TestModelId extends Id<TestModel> {
        public TestModelId(String functionalId) {
            super(functionalId, "testId-", true);
        }
    }

    @Nested
    class SnapshotTests {
        SnapshotTestModelId aggregateId = new SnapshotTestModelId("test");

        private final TestFixture testFixture = TestFixture.create(new Handler()).spy();

        @Test
        void testSnapshotRetrieved() {
            testFixture.givenCommands(new CreateSnapshotModel(aggregateId), new UpdateModel(), new UpdateModel())
                    .whenCommand(new UpdateModel())
                    .expectThat(fc -> verify(testFixture.getFluxzero().client().getEventStoreClient(),
                                             times(1)).getEvents(aggregateId.toString(), 2L, -1));
        }

        @Test
        void testPreviousUsesOlderSnapshotWhenAvailable() {
            SnapshotCounterId counterId = new SnapshotCounterId("counter");
            testFixture.givenCommands(new CreateSnapshotCounter(counterId),
                                      new IncrementSnapshotCounter(),
                                      new IncrementSnapshotCounter(),
                                      new IncrementSnapshotCounter(),
                                      new IncrementSnapshotCounter(),
                                      new IncrementSnapshotCounter(),
                                      new IncrementSnapshotCounter())
                    .given(fc -> fc.cache().clear())
                    .whenApplying(fc -> {
                        Entity<SnapshotCounterAggregate> aggregate = loadAggregate(counterId, SnapshotCounterAggregate.class);
                        return aggregate.previous().previous().get().value;
                    })
                    .expectResult(4)
                    .expectThat(fc -> verify(fc.client().getEventStoreClient()).getEvents(counterId.toString(), 2L, 2));
        }

        @Test
        void testPreviousFallsBackToEventSourcingFromStartWithoutOlderSnapshot() {
            SnapshotCounterSingleId counterId = new SnapshotCounterSingleId("single");
            testFixture.givenCommands(new CreateSingleSnapshotCounter(counterId),
                                      new IncrementSingleSnapshotCounter(),
                                      new IncrementSingleSnapshotCounter(),
                                      new IncrementSingleSnapshotCounter())
                    .given(fc -> fc.cache().clear())
                    .whenApplying(fc -> {
                        Entity<SingleSnapshotCounterAggregate> aggregate =
                                loadAggregate(counterId, SingleSnapshotCounterAggregate.class);
                        return aggregate.previous().previous().get().value;
                    })
                    .expectResult(1)
                    .expectThat(fc -> verify(fc.client().getEventStoreClient()).getEvents(counterId.toString(), -1L, 2));
        }

        @Test
        void testPreviousRestoresOlderSnapshotStateWhenCachingDepthIsExceeded() {
            DepthSnapshotCounterId counterId = new DepthSnapshotCounterId("depth");
            testFixture.givenCommands(new CreateDepthSnapshotCounter(counterId),
                                      new IncrementDepthSnapshotCounter(counterId),
                                      new IncrementDepthSnapshotCounter(counterId),
                                      new IncrementDepthSnapshotCounter(counterId),
                                      new IncrementDepthSnapshotCounter(counterId),
                                      new IncrementDepthSnapshotCounter(counterId),
                                      new IncrementDepthSnapshotCounter(counterId))
                    .given(fc -> {
                        assertEquals(List.of(5L, 2L), snapshotSequences(fc, counterId));
                        fc.cache().clear();
                    })
                    .whenApplying(fc -> {
                        Entity<DepthSnapshotCounterAggregate> aggregate =
                                loadAggregate(counterId, DepthSnapshotCounterAggregate.class);
                        return aggregate.previous().previous().get().value;
                    })
                    .expectResult(4);
        }

        private List<Long> snapshotSequences(Fluxzero fc, Object aggregateId) {
            return fc.documentStore().search(DefaultSnapshotStore.SNAPSHOT_COLLECTION)
                    .match(aggregateId.toString(), true, "aggregateId")
                    .sortBy("sequenceNumber", true)
                    .fetchAll(DefaultSnapshotStore.SnapshotDocument.class).stream()
                    .map(DefaultSnapshotStore.SnapshotDocument::sequenceNumber)
                    .toList();
        }

        private class Handler {
            @HandleCommand
            void handle(Object command) {
                loadAggregate(aggregateId).assertLegal(command).apply(command);
            }

            @HandleCommand
            void handle(CreateSnapshotCounter command) {
                loadAggregate(command.id(), SnapshotCounterAggregate.class).assertAndApply(command);
            }

            @HandleCommand
            void handle(IncrementSnapshotCounter command) {
                loadAggregate(new SnapshotCounterId("counter"), SnapshotCounterAggregate.class).assertAndApply(command);
            }

            @HandleCommand
            void handle(CreateSingleSnapshotCounter command) {
                loadAggregate(command.id(), SingleSnapshotCounterAggregate.class).assertAndApply(command);
            }

            @HandleCommand
            void handle(IncrementSingleSnapshotCounter command) {
                loadAggregate(new SnapshotCounterSingleId("single"), SingleSnapshotCounterAggregate.class)
                        .assertAndApply(command);
            }

            @HandleCommand
            void handle(CreateDepthSnapshotCounter command) {
                loadAggregate(command.id(), DepthSnapshotCounterAggregate.class).assertAndApply(command);
            }

            @HandleCommand
            void handle(IncrementDepthSnapshotCounter command) {
                loadAggregate(command.id(), DepthSnapshotCounterAggregate.class).assertAndApply(command);
            }

        }
    }

    static class SnapshotTestModelId extends Id<TestModelForSnapshotting> {
        SnapshotTestModelId(String functionalId) {
            super(functionalId, TestModelForSnapshotting.class, "testId-", true);
        }
    }

    record CreateSnapshotModel(SnapshotTestModelId id) {
    }

    @Aggregate(snapshotPeriod = 3, cached = false)
    @Value
    static class TestModelForSnapshotting {
        SnapshotTestModelId id;
        String content = "somecontent";

        @Apply
        public static TestModelForSnapshotting create(CreateSnapshotModel event) {
            return new TestModelForSnapshotting(event.id());
        }

        @Apply
        TestModelForSnapshotting update(UpdateModel event) {
            return this;
        }
    }

    static class SnapshotCounterId extends Id<SnapshotCounterAggregate> {
        SnapshotCounterId(String functionalId) {
            super(functionalId, SnapshotCounterAggregate.class, "counter-", true);
        }
    }

    record CreateSnapshotCounter(SnapshotCounterId id) {
    }

    record IncrementSnapshotCounter() {
    }

    @Aggregate(snapshotPeriod = 3, maxSnapshotCount = 2, cached = false)
    @Value
    static class SnapshotCounterAggregate {
        SnapshotCounterId id;
        int value;

        @Apply
        static SnapshotCounterAggregate create(CreateSnapshotCounter event) {
            return new SnapshotCounterAggregate(event.id(), 0);
        }

        @Apply
        SnapshotCounterAggregate apply(IncrementSnapshotCounter event) {
            return new SnapshotCounterAggregate(id, value + 1);
        }
    }

    static class SnapshotCounterSingleId extends Id<SingleSnapshotCounterAggregate> {
        SnapshotCounterSingleId(String functionalId) {
            super(functionalId, SingleSnapshotCounterAggregate.class, "counter-", true);
        }
    }

    record CreateSingleSnapshotCounter(SnapshotCounterSingleId id) {
    }

    record IncrementSingleSnapshotCounter() {
    }

    @Aggregate(snapshotPeriod = 3, cached = false)
    @Value
    static class SingleSnapshotCounterAggregate {
        SnapshotCounterSingleId id;
        int value;

        @Apply
        static SingleSnapshotCounterAggregate create(CreateSingleSnapshotCounter event) {
            return new SingleSnapshotCounterAggregate(event.id(), 0);
        }

        @Apply
        SingleSnapshotCounterAggregate apply(IncrementSingleSnapshotCounter event) {
            return new SingleSnapshotCounterAggregate(id, value + 1);
        }
    }

    static class DepthSnapshotCounterId extends Id<DepthSnapshotCounterAggregate> {
        DepthSnapshotCounterId(String functionalId) {
            super(functionalId, DepthSnapshotCounterAggregate.class, "counter-", true);
        }
    }

    record CreateDepthSnapshotCounter(DepthSnapshotCounterId id) {
    }

    record IncrementDepthSnapshotCounter(DepthSnapshotCounterId id) {
    }

    @Aggregate(snapshotPeriod = 3, maxSnapshotCount = 2, cachingDepth = 0)
    @Value
    static class DepthSnapshotCounterAggregate {
        DepthSnapshotCounterId id;
        int value;

        @Apply
        static DepthSnapshotCounterAggregate create(CreateDepthSnapshotCounter event) {
            return new DepthSnapshotCounterAggregate(event.id(), 0);
        }

        @Apply
        DepthSnapshotCounterAggregate apply(IncrementDepthSnapshotCounter event) {
            return new DepthSnapshotCounterAggregate(id, value + 1);
        }
    }

    @Nested
    class NotEventSourced {
        private final TestFixture testFixture = TestFixture.create(new Handler()).spy();

        @Test
        void testIgnoreSnapshotPeriodWhenNotEventSourced() {
            testFixture.givenCommands(new CreateModel())
                    .whenCommand(new UpdateModel())
                    .expectThat(fc -> {
                        verify(testFixture.getFluxzero().client().getEventStoreClient(),
                               times(0)).getEvents(anyString(), anyLong());
                        assertEquals(1, fc.documentStore().search(DefaultSnapshotStore.SNAPSHOT_COLLECTION)
                                .fetchAll().size());
                        TestModelNotEventSourced result =
                                loadAggregate(aggregateId.toString(), TestModelNotEventSourced.class).get();
                        assertTrue(result.getNames().size() == 2
                                   && result.getNames().get(1).equals(UpdateModel.class.getSimpleName()));
                    });
        }

        @Test
        void notEventSourcedAggregateStillStoresAndPublishesEventsByDefault() {
            testFixture.whenCommand(new CreateModel())
                    .expectEvents(new CreateModel())
                    .expectThat(fc -> assertEquals(
                            1L, fc.eventStore().getEvents(aggregateId.toString()).count()));
        }

        @Test
        void notEventSourcedAggregateIsNotBlockedByDispatchInterceptor() {
            TestFixture.create(DefaultFluxzero.builder()
                                       .addDispatchInterceptor((message, messageType, topic) -> null,
                                                               MessageType.EVENT),
                               new SearchableHandler())
                    .givenCommands(new CreateModel(), new UpdateModel())
                    .whenApplying(fc -> loadAggregate(aggregateId.toString(),
                                                      SearchableTestModelNotEventSourced.class).get())
                    .<SearchableTestModelNotEventSourced>expectResult()
                    .expectResult(result -> result.getNames()
                            .equals(List.of(CreateModel.class.getSimpleName(), UpdateModel.class.getSimpleName())));
        }

        @Test
        void notEventSourcedAggregatePublishesDispatchInterceptedEventAfterApply() {
            TestFixture.create(DefaultFluxzero.builder()
                                       .addDispatchInterceptor((message, messageType, topic) ->
                                                                       message.getPayload() instanceof UpdateModel
                                                                               ? message.withPayload(new CreateModel())
                                                                               : message,
                                                               MessageType.EVENT),
                               new Handler())
                    .givenCommands(new CreateModel())
                    .whenCommand(new UpdateModel())
                    .expectEvents(new CreateModel())
                    .expectThat(fc -> {
                        TestModelNotEventSourced result =
                                loadAggregate(aggregateId.toString(), TestModelNotEventSourced.class).get();
                        assertEquals(List.of(CreateModel.class.getSimpleName(), UpdateModel.class.getSimpleName()),
                                     result.getNames());
                    });
        }

        @Test
        void searchableNotEventSourcedAggregatePublishesInterceptApplyResult() {
            TestFixture.create(new UpsertSearchableHandler())
                    .whenCommand(new UpsertSearchableModel())
                    .expectEvents(new AddSearchableModel())
                    .expectThat(fc -> {
                        SearchableUpsertModel result =
                                loadAggregate("searchable-upsert", SearchableUpsertModel.class).get();
                        assertEquals(1, result.getCount());
                    });
        }

        @Test
        void searchableNotEventSourcedAggregateDoesNotPublishInterceptedUpdateWithNeverPublication() {
            TestFixture.create(new UpsertSearchableHandler())
                    .givenCommands(new UpsertSearchableModel())
                    .whenCommand(new UpsertSearchableModel())
                    .expectNoEvents()
                    .expectThat(fc -> {
                        SearchableUpsertModel result =
                                loadAggregate("searchable-upsert", SearchableUpsertModel.class).get();
                        assertEquals(2, result.getCount());
                    });
        }

        private static class Handler {
            @HandleCommand
            void handle(Object command) {
                loadAggregate(aggregateId.toString(), TestModelNotEventSourced.class).assertLegal(command)
                        .apply(command);
            }
        }

        private static class SearchableHandler {
            @HandleCommand
            void handle(Object command) {
                loadAggregate(aggregateId.toString(), SearchableTestModelNotEventSourced.class).assertLegal(command)
                        .apply(command);
            }
        }

        private static class UpsertSearchableHandler {
            @HandleCommand
            void handle(UpsertSearchableModel command) {
                loadAggregate("searchable-upsert", SearchableUpsertModel.class)
                        .assertAndApply(command)
                        .commit();
            }
        }
    }

    @Aggregate(eventSourced = false, snapshotPeriod = 3, cached = false)
    @Value
    @NoArgsConstructor
    static class TestModelNotEventSourced {
        List<String> names = new ArrayList<>();

        @Apply
        public TestModelNotEventSourced(CreateModel event) {
            names.add(event.getClass().getSimpleName());
        }

        @Apply
        public TestModelNotEventSourced apply(UpdateModel event) {
            names.add(event.getClass().getSimpleName());
            return this;
        }
    }

    @Aggregate(eventSourced = false, cached = false, searchable = true)
    @Value
    @NoArgsConstructor
    static class SearchableTestModelNotEventSourced {
        List<String> names = new ArrayList<>();

        @Apply
        public SearchableTestModelNotEventSourced(CreateModel event) {
            names.add(event.getClass().getSimpleName());
        }

        @Apply
        public SearchableTestModelNotEventSourced apply(UpdateModel event) {
            names.add(event.getClass().getSimpleName());
            return this;
        }
    }

    record UpsertSearchableModel() {
        @InterceptApply
        Object intercept(@Nullable SearchableUpsertModel model) {
            return model == null ? new AddSearchableModel() : new UpdateSearchableModel();
        }
    }

    record AddSearchableModel() {
        @Apply
        SearchableUpsertModel create() {
            return new SearchableUpsertModel(1);
        }
    }

    record UpdateSearchableModel() {
        @Apply(eventPublication = NEVER)
        SearchableUpsertModel update(SearchableUpsertModel model) {
            return new SearchableUpsertModel(model.count + 1);
        }
    }

    @Aggregate(eventSourced = false, cached = false, searchable = true)
    @Value
    static class SearchableUpsertModel {
        @EntityId
        String id = "searchable-upsert";
        int count;
    }

    @Nested
    class WithFactoryMethod {
        private final TestFixture testFixture = TestFixture.create(new Handler()).spy();

        @Test
        void testCreateUsingFactoryMethod() {
            testFixture.whenCommand(new CreateModel())
                    .expectThat(fc -> verify(testFixture.getFluxzero().client().getEventStoreClient(), times(1))
                            .storeEvents(anyString(), anyList(), eq(false)));
        }

        private static class Handler {
            @HandleCommand
            void handle(CreateModel command) {
                loadAggregate(aggregateId.toString(), TestModelWithFactoryMethod.class).apply(command);
            }
        }
    }

    @Aggregate
    static class TestModelWithFactoryMethod {
        @Apply
        static TestModelWithFactoryMethod handle(CreateModel event) {
            return new TestModelWithFactoryMethod();
        }
    }

    @Nested
    class WithFactoryMethodAndSameInstanceMethod {

        private final TestFixture testFixture = TestFixture.create(new Handler()).spy();

        @Test
        void testCreateUsingFactoryMethodIfInstanceMethodForSamePayloadExists() {

            testFixture.whenCommand(new CreateModel())
                    .expectThat(fc -> verify(testFixture.getFluxzero().client().getEventStoreClient(), times(1))
                            .storeEvents(anyString(), anyList(), eq(false)));
        }

        private class Handler {
            @HandleCommand
            void handle(Object command) {
                loadAggregate(aggregateId.toString(), TestModelWithFactoryMethodAndSameInstanceMethod.class)
                        .assertLegal(command).apply(command);
            }

        }
    }

    @Aggregate
    static class TestModelWithFactoryMethodAndSameInstanceMethod {
        @Apply
        static TestModelWithFactoryMethodAndSameInstanceMethod handleStatic(CreateModel event) {
            return new TestModelWithFactoryMethodAndSameInstanceMethod();
        }

        @Apply
        public TestModelWithFactoryMethodAndSameInstanceMethod handle(CreateModel event) {
            return this;
        }
    }

    @Nested
    class WithoutFactoryMethodOrConstructor {

        private final TestFixture testFixture = TestFixture.create(new Handler());

        private class Handler {
            @HandleCommand
            void handle(CreateModel command) {
                loadAggregate(aggregateId.toString(), TestModelWithoutFactoryMethodOrConstructor.class)
                        .assertLegal(command).apply(command);
            }
        }
    }

    @Aggregate
    static class TestModelWithoutFactoryMethodOrConstructor {
        @Apply
        public TestModelWithoutFactoryMethodOrConstructor handle(CreateModel event) {
            return this;
        }
    }

    @Nested
    class WithoutApplyEvent {

        private final TestFixture testFixture = TestFixture.create(new Handler());

        @Test
        void testCreateViaEvent() {
            testFixture.givenCommands(new CreateModelFromEvent())
                    .whenQuery(new GetModel())
                    .<TestModelWithoutApplyEvent>expectResult(r -> r.firstEvent.equals(new CreateModelFromEvent()));
        }

        @Test
        void testCreateViaEventInterfaceMethod() {
            testFixture.givenCommands(new CreateModelFromEventConcrete()).whenQuery(new GetModel())
                    .<TestModelWithoutApplyEvent>expectResult(
                            r -> r.firstEvent.equals(new CreateModelFromEventConcrete()));
        }

        @Test
        void testUpdateViaEvent() {
            testFixture.givenCommands(new CreateModelFromEvent(), new UpdateModelFromEvent()).whenQuery(new GetModel())
                    .<TestModelWithoutApplyEvent>expectResult(r -> r.secondEvent.equals(new UpdateModelFromEvent()));
        }

        @Test
        void testUpsertViaEventIfNotExists() {
            testFixture.givenCommands(new UpsertModelFromEvent()).whenQuery(new GetModel())
                    .<TestModelWithoutApplyEvent>expectResult(r -> r.firstEvent.equals(new UpsertModelFromEvent()));
        }

        @Test
        void testUpsertViaEventIfExists() {
            testFixture.givenCommands(new UpsertModelFromEvent(), new UpsertModelFromEvent()).whenQuery(new GetModel())
                    .<TestModelWithoutApplyEvent>expectResult(r -> r.secondEvent.equals(new UpsertModelFromEvent()));
        }

        @Test
        void testUpsertViaEventIfNotExists_nullableModel() {
            testFixture.givenCommands(new UpsertModelWithNullable()).whenQuery(new GetModel())
                    .<TestModelWithoutApplyEvent>expectResult(r -> r.firstEvent.equals(new UpsertModelWithNullable()));
        }

        @Test
        void testUpsertViaEventIfNotExists_nullableModelInterface() {
            testFixture.givenCommands(new UpsertModelWithNullableClass()).whenQuery(new GetModel())
                    .<TestModelWithoutApplyEvent>expectResult(
                            r -> r.firstEvent.equals(new UpsertModelWithNullableClass()));
        }

        @Test
        void testUpsertViaEventIfExists_nullableModel() {
            testFixture.givenCommands(new UpsertModelWithNullable(), new UpsertModelWithNullable())
                    .whenQuery(new GetModel())
                    .<TestModelWithoutApplyEvent>expectResult(r -> r.secondEvent.equals(new UpsertModelWithNullable()));
        }

        @Test
        void testAccessToPrevious() {
            testFixture.givenCommands(new CreateModelFromEvent()).whenCommand(new UpdateModelFromEvent())
                    .expectThat(fc -> {
                        Entity<TestModelWithoutApplyEvent> aggregateRoot =
                                testFixture.getFluxzero().aggregateRepository()
                                        .load(aggregateId.toString(), TestModelWithoutApplyEvent.class);
                        assertEquals(aggregateRoot.get().firstEvent, aggregateRoot.previous().get().firstEvent);
                        assertEquals(aggregateRoot.get().secondEvent, new UpdateModelFromEvent());
                        assertNull(aggregateRoot.previous().get().secondEvent);
                    });
        }

        @Test
        void testPlayBackToConditionEndsWithEmptyOptional() {
            testFixture.givenCommands(new CreateModelFromEvent(), new UpsertModelFromEvent())
                    .whenQuery(new GetPlayBackedAggregate()).expectNoResult();
        }

        @Test
        void testApplyInApply() {
            @Value
            class CreateAnotherAggregateInApply {
                String nextAggregate;

                @Apply
                TestModelWithoutApplyEvent apply() {
                    loadAggregate(nextAggregate, TestModelWithoutApplyEvent.class).apply(new CreateModelFromEvent());
                    return TestModelWithoutApplyEvent.builder().firstEvent(this).build();
                }
            }

            testFixture
                    .whenCommand(new CreateAnotherAggregateInApply("another"))
                    .expectOnlyEvents(new CreateAnotherAggregateInApply("another"),
                                      new CreateModelFromEvent());
        }

        private static class Handler {
            @HandleCommand
            void handle(Object command) {
                loadAggregate(aggregateId.toString(), TestModelWithoutApplyEvent.class).assertLegal(command)
                        .apply(command);
            }

            @HandleQuery
            TestModelWithoutApplyEvent handle(GetModel query) {
                return loadAggregate(aggregateId.toString(), TestModelWithoutApplyEvent.class).get();
            }

            @HandleQuery
            Optional<Entity<TestModelWithoutApplyEvent>> handle(GetPlayBackedAggregate query) {
                return loadAggregate(aggregateId.toString(), TestModelWithoutApplyEvent.class)
                        .playBackToCondition(a -> false);
            }
        }
    }

    record CreateModelFromEvent() {
        @Apply
        public TestModelWithoutApplyEvent apply() {
            return TestModelWithoutApplyEvent.builder().firstEvent(this).build();
        }
    }

    interface CreateModelFromEventInterface {
        @Apply
        TestModelWithoutApplyEvent apply();
    }

    record CreateModelFromEventConcrete() implements CreateModelFromEventInterface {
        @Override
        public TestModelWithoutApplyEvent apply() {
            return TestModelWithoutApplyEvent.builder().firstEvent(this).build();
        }
    }

    record UpsertModelFromEvent() {
        @Apply
        TestModelWithoutApplyEvent apply() {
            return TestModelWithoutApplyEvent.builder().firstEvent(this).build();
        }

        @Apply
        TestModelWithoutApplyEvent apply(TestModelWithoutApplyEvent aggregate) {
            return aggregate.toBuilder().secondEvent(this).build();
        }
    }

    record UpsertModelWithNullable() {
        @Apply
        TestModelWithoutApplyEvent apply(@Nullable TestModelWithoutApplyEvent aggregate) {
            return aggregate == null
                    ? TestModelWithoutApplyEvent.builder().firstEvent(this).build()
                    : aggregate.toBuilder().secondEvent(this).build();
        }
    }

    record UpsertModelWithNullableClass() implements UpsertModelWithNullableInterface {
        @Override
        public TestModelWithoutApplyEvent apply(TestModelWithoutApplyEvent aggregate) {
            return aggregate == null
                    ? TestModelWithoutApplyEvent.builder().firstEvent(this).build()
                    : aggregate.toBuilder().secondEvent(this).build();
        }
    }

    interface UpsertModelWithNullableInterface {
        @Apply
        TestModelWithoutApplyEvent apply(@Nullable TestModelWithoutApplyEvent aggregate);
    }

    record UpdateModelFromEvent() {
        @Apply
        TestModelWithoutApplyEvent apply(TestModelWithoutApplyEvent aggregate) {
            return aggregate.toBuilder().secondEvent(this).build();
        }
    }

    record GetPlayBackedAggregate() {
    }

    @Aggregate
    @Builder(toBuilder = true)
    record TestModelWithoutApplyEvent(Object firstEvent, Object secondEvent) {
    }

    @AllArgsConstructor
    static class AggregateEventRoutingHandler {
        Class<?> aggregateType;

        @HandleCommand
        void handle(ApplyRoutedAggregateEvent command) {
            loadAggregate(command.aggregateId(), aggregateType).apply(
                    new RoutedAggregateEvent(command.eventRoutingKey()));
        }
    }

    record ApplyRoutedAggregateEvent(@RoutingKey String aggregateId, String eventRoutingKey) {
    }

    record RoutedAggregateEvent(@RoutingKey String routingKey) {
    }

    @Aggregate
    static class MessageRoutedAggregate {
        String routingKey;

        @Apply
        public MessageRoutedAggregate(RoutedAggregateEvent event) {
            this.routingKey = event.routingKey();
        }
    }

    @Aggregate(eventRouting = AggregateEventRouting.AGGREGATE_ID)
    static class AggregateIdRoutedAggregate {
        String routingKey;

        @Apply
        public AggregateIdRoutedAggregate(RoutedAggregateEvent event) {
            this.routingKey = event.routingKey();
        }
    }

    @Aggregate
    static class MessageRoutedAggregateWithApplyOverride {
        String routingKey;

        @Apply(eventRouting = AggregateEventRouting.AGGREGATE_ID)
        public MessageRoutedAggregateWithApplyOverride(RoutedAggregateEvent event) {
            this.routingKey = event.routingKey();
        }
    }

    @Aggregate(eventRouting = AggregateEventRouting.AGGREGATE_ID)
    static class AggregateIdRoutedAggregateWithApplyOverride {
        String routingKey;

        @Apply(eventRouting = AggregateEventRouting.MESSAGE_ROUTING_KEY)
        public AggregateIdRoutedAggregateWithApplyOverride(RoutedAggregateEvent event) {
            this.routingKey = event.routingKey();
        }
    }

    record CreateModel() {
    }

    record UpdateModel() {
    }

    record ApplyWhileApplying() {
    }

    record GetModel() {
    }

    record ApplyInQuery() {
    }

    record ApplyNonsense() {
    }

    record RecordUser() {
    }

    record ProtectedDataEvent(@ProtectData @NotNull String value) {
    }

    record FailToCreateModel() {
    }

    record FailsAfterApply() {
    }

    record CreateModelWithMetadata() {
    }

    @Aggregate(cached = false)
    @lombok.Data
    @NoArgsConstructor
    static class UserAwareAggregate {
        List<String> users = new ArrayList<>();

        @Apply
        public UserAwareAggregate(RecordUser event, User user) {
            users.add(user.getName());
        }
    }

    @Aggregate
    @lombok.Data
    @NoArgsConstructor
    static class ProtectedDataAggregate {
        List<String> values = new ArrayList<>();

        @Apply
        public ProtectedDataAggregate(ProtectedDataEvent event) {
            values.add(event.value());
        }
    }

    @AllArgsConstructor
    static class SelfApplyingCommand {
        Class<?> aggregateClass;

        @HandleCommand
        void handle() {
            loadAggregate("test", aggregateClass).assertAndApply(this);
        }
    }
}
