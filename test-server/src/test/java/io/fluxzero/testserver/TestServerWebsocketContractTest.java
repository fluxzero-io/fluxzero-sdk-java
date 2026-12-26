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
 *
 */

package io.fluxzero.testserver;

import com.sun.management.HotSpotDiagnosticMXBean;
import io.fluxzero.common.api.Data;
import io.fluxzero.common.api.Metadata;
import io.fluxzero.common.api.Request;
import io.fluxzero.common.api.SerializedMessage;
import io.fluxzero.common.api.keyvalue.KeyValuePair;
import io.fluxzero.common.api.keyvalue.StoreProtectedValue;
import io.fluxzero.common.api.modeling.AwaitModelGraphProjection;
import io.fluxzero.common.api.modeling.CommitModels;
import io.fluxzero.common.api.modeling.CommitModelsResult;
import io.fluxzero.common.api.modeling.GetModelChange;
import io.fluxzero.common.api.modeling.GetModelEvents;
import io.fluxzero.common.api.modeling.ModelCommitStep;
import io.fluxzero.common.api.modeling.ModelCommitTarget;
import io.fluxzero.common.api.modeling.ModelConflictPolicy;
import io.fluxzero.common.api.modeling.ModelDocumentMutation;
import io.fluxzero.common.api.modeling.ModelGraphProjectionConfiguration;
import io.fluxzero.common.api.modeling.ModelRelationship;
import io.fluxzero.common.api.modeling.RegisterModelGraphProjection;
import io.fluxzero.common.api.modeling.Relationship;
import io.fluxzero.common.api.modeling.RepairRelationships;
import io.fluxzero.common.api.modeling.UpdateRelationships;
import io.fluxzero.common.api.scheduling.SerializedSchedule;
import io.fluxzero.common.api.search.AdoptModelMigration;
import io.fluxzero.common.api.search.CreateAuditTrail;
import io.fluxzero.common.api.search.DocumentUpdate;
import io.fluxzero.common.api.search.FacetEntry;
import io.fluxzero.common.api.search.GetDocument;
import io.fluxzero.common.api.search.GetDocuments;
import io.fluxzero.common.api.search.GetModelMigration;
import io.fluxzero.common.api.search.GetModelMigrations;
import io.fluxzero.common.api.search.HasDocument;
import io.fluxzero.common.api.search.ModelGraphComposition;
import io.fluxzero.common.api.search.SearchCollection;
import io.fluxzero.common.api.search.SearchCollectionType;
import io.fluxzero.common.api.search.SearchDocuments;
import io.fluxzero.common.api.search.SearchQuery;
import io.fluxzero.common.api.search.SerializedDocument;
import io.fluxzero.common.api.search.SetCollectionRetention;
import io.fluxzero.common.api.tracking.ClaimSegmentResult;
import io.fluxzero.common.api.tracking.MessageBatch;
import io.fluxzero.common.api.tracking.Position;
import io.fluxzero.common.api.tracking.SegmentRange;
import io.fluxzero.common.serialization.compression.CompressionAlgorithm;
import io.fluxzero.common.tracking.Tracker;
import io.fluxzero.common.search.Document;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.common.Message;
import io.fluxzero.sdk.common.serialization.DeserializingMessage;
import io.fluxzero.sdk.common.websocket.JdkWebsocketConnector;
import io.fluxzero.sdk.common.websocket.ServiceUrlBuilder;
import io.fluxzero.sdk.common.websocket.WebsocketCloseReason;
import io.fluxzero.sdk.common.websocket.WebsocketConnectionOptions;
import io.fluxzero.sdk.common.websocket.WebsocketEndpoint;
import io.fluxzero.sdk.common.websocket.WebsocketSession;
import io.fluxzero.sdk.configuration.DefaultFluxzero;
import io.fluxzero.sdk.configuration.client.WebSocketClient;
import io.fluxzero.sdk.modeling.Graph;
import io.fluxzero.sdk.persisting.eventsourcing.AggregateEventStream;
import io.fluxzero.sdk.persisting.eventsourcing.client.EventStoreClient;
import io.fluxzero.sdk.persisting.keyvalue.client.KeyValueClient;
import io.fluxzero.sdk.persisting.keyvalue.client.WebsocketKeyValueClient;
import io.fluxzero.sdk.persisting.search.SearchHit;
import io.fluxzero.sdk.persisting.search.client.SearchClient;
import io.fluxzero.sdk.publishing.client.GatewayClient;
import io.fluxzero.sdk.scheduling.client.SchedulingClient;
import io.fluxzero.sdk.tracking.ConsumerConfiguration;
import io.fluxzero.sdk.tracking.client.TrackingClient;
import org.eclipse.jetty.server.Server;
import org.eclipse.jetty.server.ServerConnector;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.extension.TestWatcher;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;

import java.lang.management.ManagementFactory;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.IntStream;

import static io.fluxzero.common.Guarantee.STORED;
import static io.fluxzero.common.MessageType.CUSTOM;
import static io.fluxzero.common.MessageType.EVENT;
import static io.fluxzero.common.MessageType.METRICS;
import static io.fluxzero.common.MessageType.QUERY;
import static io.fluxzero.common.api.search.BulkUpdate.Type.delete;
import static io.fluxzero.common.api.search.BulkUpdate.Type.index;
import static io.fluxzero.common.api.search.SearchCollectionType.regular;
import static io.fluxzero.common.search.Document.EntryType.TEXT;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;

@Execution(ExecutionMode.CONCURRENT)
class TestServerWebsocketContractTest {
    @RegisterExtension
    static final TestWatcher failureThreads = new TestWatcher() {
        @Override
        public void testFailed(ExtensionContext context, Throwable cause) {
            try {
                Path reports = Path.of("target", "surefire-reports").toAbsolutePath();
                Files.createDirectories(reports);
                // Unlike Thread.getAllStackTraces(), this also captures blocked virtual handlers.
                ManagementFactory.getPlatformMXBean(HotSpotDiagnosticMXBean.class).dumpThreads(
                        reports.resolve(context.getRequiredTestMethod().getName() + "-" + UUID.randomUUID()
                                        + "-threads.txt").toString(),
                        HotSpotDiagnosticMXBean.ThreadDumpFormat.TEXT_PLAIN);
            } catch (Exception diagnosticFailure) {
                cause.addSuppressed(diagnosticFailure);
            }
        }
    };

    private static final int[] FULL_SEGMENT = new int[]{0, SegmentRange.MAX_SEGMENT};
    private static final long TIMEOUT_SECONDS = 5L;
    private static final Map<String, CompletableFuture<Void>> pendingTrackerRequests = new ConcurrentHashMap<>();
    private static Server server;
    private static int port;

    @BeforeAll
    static void beforeAll() {
        server = TestServer.startServer(new java.net.InetSocketAddress("127.0.0.1", 0), TestServerWebsocketContractTest::onTrackerRequest);
        port = localPort(server);
    }

    @AfterAll
    static void afterAll() throws Exception {
        if (server != null) {
            server.stop();
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void protectedModelErasureOverWebsocket(boolean named) {
        var builder = DefaultFluxzero.builder().addPropertySource(name ->
                "fluxzero.protectedData.manageLifecycle".equals(name)
                        || "fluxzero.protectedData.dropOnModelDeletion".equals(name) ? "true" : null);
        try (var app = builder.build(client("protected", named ? UUID.randomUUID().toString() : null))) {
            app.apply(fc -> fc.executeModelCommit(new Message(new AddSecret("id", "value"))).join());
            var event = app.client().getTrackingClient(EVENT).readFromIndex(0, 10).getFirst();
            String key = (String) event.getMetadata().get("$protectedData", Map.class).get("secret");
            assertEquals("value", app.keyValueStore().get(key));
            app.modelRepository().deleteModel("id", io.fluxzero.common.api.modeling.ModelDeletionCascade.NONE).join();
            assertNull(app.keyValueStore().get(key));
        }
    }

    @io.fluxzero.sdk.modeling.Model
    record Secret(@io.fluxzero.sdk.modeling.EntityId String id, String secret) {}

    record AddSecret(String id, @io.fluxzero.sdk.publishing.dataprotection.ProtectData String secret) {
        @io.fluxzero.sdk.persisting.eventsourcing.Apply Secret create() { return new Secret(id, secret); }
    }

    @Test
    void absentAliasedCompanionDoesNotReplayItsParentOverWebsocket() {
        var client = client("companion-alias");
        var id = new AliasParentId("one");
        io.fluxzero.sdk.test.TestFixture.createAsync(io.fluxzero.sdk.configuration.DefaultFluxzero.builder(), client)
                .givenCommands(new CreateAliasParent(id))
                .whenExecuting(fc -> {
                    assertNull(io.fluxzero.sdk.Fluxzero.loadModel(id, AliasCompanion.class).get());
                    assertNull(fc.modelRepository().loadCurrent((Object) id, AliasCompanion.class).get());
                    assertNull(io.fluxzero.sdk.Fluxzero.loadGraph(id, AliasCompanion.class).get());
                    assertNull(io.fluxzero.sdk.Fluxzero.loadCurrentGraph(id, AliasCompanion.class).get());
                }).expectSuccessfulResult().expectNoErrors()
                .andThen().whenCommand(new CreateAliasCompanion(id, "alias-code"))
                .expectSuccessfulResult().expectNoErrors()
                .expectThat(fc -> assertEquals(new AliasCompanion(id, "alias-code"),
                        io.fluxzero.sdk.Fluxzero.loadGraph("alias-code", AliasCompanion.class).get()));
    }

    @Test
    void givenEventsApplyEveryResultOfASplitUpcastOverWebsocket() {
        var old = new SerializedMessage(new io.fluxzero.common.api.Data<>(
                "{\"id\":\"split\"}".getBytes(UTF_8), "com.example.LegacySplit", 0, io.fluxzero.common.api.Data.JSON_FORMAT),
                Metadata.empty(), "legacy", 0L);
        var fixture = io.fluxzero.sdk.test.TestFixture.createAsync(DefaultFluxzero.builder(), client("split-upcast"))
                .registerCasters(new SplitUpcaster());
        try {
            fixture.givenEvents(old, old)
                    .whenApplying(fc -> io.fluxzero.sdk.Fluxzero.loadModel("split", SplitModel.class).get())
                    .expectResult(new SplitModel("split", 3)).expectNoErrors();
        } finally {
            fixture.getFluxzero().close();
        }
    }

    @Test
    void aggregateEventsOfASplitUpcastAreCapturedAndAwaitedOverWebsocket() {
        var old = new SerializedMessage(new io.fluxzero.common.api.Data<>(
                "{\"id\":\"split\"}".getBytes(UTF_8), "com.example.LegacySplit", 0, io.fluxzero.common.api.Data.JSON_FORMAT),
                Metadata.empty(), "legacy", 0L);
        var handled = new java.util.concurrent.atomic.AtomicInteger();
        var fixture = io.fluxzero.sdk.test.TestFixture.createAsync(
                DefaultFluxzero.builder(), client("split-aggregate"), new Object() {
                    @io.fluxzero.sdk.tracking.handling.HandleEvent
                    void handle(CountSplit event) {
                        handled.incrementAndGet();
                    }
                }).registerCasters(new SplitUpcaster());
        try {
            var event = new CountSplit("split");
            fixture.whenEventsAreApplied("split", SplitAggregate.class, old)
                    .expectOnlyEvents(event, event, event).expectNoErrors();
            assertEquals(3, handled.get());
        } finally {
            fixture.getFluxzero().close();
        }
    }

    @io.fluxzero.sdk.modeling.Aggregate
    record SplitAggregate(@io.fluxzero.sdk.modeling.EntityId String id, int count) {
        @io.fluxzero.sdk.persisting.eventsourcing.Apply
        static SplitAggregate create(CountSplit event) {
            return new SplitAggregate(event.id(), 1);
        }

        @io.fluxzero.sdk.persisting.eventsourcing.Apply
        SplitAggregate count(CountSplit event) {
            return new SplitAggregate(id, count + 1);
        }
    }

    @io.fluxzero.sdk.modeling.Model
    record SplitModel(@io.fluxzero.sdk.modeling.EntityId String id, int count) {}

    record CountSplit(String id) {
        @io.fluxzero.sdk.persisting.eventsourcing.Apply
        SplitModel apply(@jakarta.annotation.Nullable SplitModel current) {
            return new SplitModel(id, current == null ? 1 : current.count() + 1);
        }
    }

    static class SplitUpcaster {
        @io.fluxzero.sdk.common.serialization.casting.Upcast(type = "com.example.LegacySplit", revision = 0)
        java.util.stream.Stream<io.fluxzero.common.api.Data<com.fasterxml.jackson.databind.JsonNode>> split(
                io.fluxzero.common.api.Data<com.fasterxml.jackson.databind.JsonNode> input) {
            return java.util.stream.Stream.generate(() -> input.withType(CountSplit.class.getName())).limit(3);
        }
    }

    @Test
    void graphReadMetricsKeepTheTriggerDuringModelApplyAndReplay() {
        var config = clientConfig("apply-metrics", UUID.randomUUID().toString(), null)
                .toBuilder().disableMetrics(false).build().withGatewaySessions(METRICS, 1);
        var phaseByRequest = new ConcurrentHashMap<String, String>();
        var builder = DefaultFluxzero.builder().disableShutdownHook().disableKeepalive()
                .addDispatchInterceptor((message, type, topic) -> {
                    if (Graph.isApplying() && message.getPayload() instanceof GetModelEvents.Metric) {
                        String requestId = message.getMetadata().get("requestId");
                        assertNull(phaseByRequest.putIfAbsent(requestId, Graph.isLoading() ? "replay" : "update"),
                                   "Nested publication reached the interceptor");
                        var failure = assertThrows(IllegalStateException.class,
                                () -> Fluxzero.publishMetrics(message.getPayload(), message.getMetadata()));
                        assertTrue(failure.getMessage().contains("FZ-SDK-0011"));
                    }
                    return message;
                }, METRICS);
        // Only an event without an outcome repeats its apply, as those of older SDKs do.
        var client = new WebSocketClient(config, null) {
            @Override
            protected EventStoreClient createEventStoreClient() {
                EventStoreClient storage = super.createEventStoreClient();
                EventStoreClient result = mock(EventStoreClient.class, delegatesTo(storage));
                doAnswer(call -> storage.commitModels(call.<CommitModels>getArgument(0).withoutOutcomes()))
                        .when(result).commitModels(any());
                return result;
            }
        };
        try (var app = builder.build(client)) {
            var update = new Message(new CreateReading("counter"), Metadata.of("$traceId", "write-trace"));
            app.apply(fc -> fc.executeModelCommit(update).join());
            var read = new DeserializingMessage(new Message("read", Metadata.of("$traceId", "read-trace")),
                                                QUERY, app.serializer());
            assertEquals(new Reading("counter", false), app.apply(fc -> read.apply(
                    ignored -> Fluxzero.loadCurrentGraph("counter", Reading.class).get())));

            // Wait for earlier metrics on this session to reach the server before reading the log.
            app.metricsGateway().publish("fence", Metadata.empty(), STORED).join();
            var metrics = app.client().getTrackingClient(METRICS).readFromIndex(0L, 1000).stream()
                    .filter(m -> GetModelEvents.Metric.class.getName().equals(m.getType()))
                    .map(SerializedMessage::getMetadata)
                    .filter(m -> phaseByRequest.containsKey(m.get("requestId"))).toList();
            assertEquals(List.of("update", "replay"),
                         metrics.stream().map(m -> phaseByRequest.get(m.get("requestId"))).toList());
            assertEquals(List.of("write-trace", "read-trace"), metrics.stream().map(m -> m.get("$traceId")).toList());
            assertEquals(List.of(update.getMessageId(), read.getMessageId()),
                         metrics.stream().map(m -> m.get("$correlationId")).toList());
        }
    }

    @io.fluxzero.sdk.modeling.Model(searchable = false, cached = false)
    record Reading(@io.fluxzero.sdk.modeling.EntityId String id, boolean present) {}

    record CreateReading(String id) {
        @io.fluxzero.sdk.persisting.eventsourcing.Apply
        Reading apply() {
            return new Reading(id, Fluxzero.loadGraph("other", Reading.class).isPresent());
        }
    }

    @Test
    void replayReadsTheAncestorRelationshipsOfAPeriodOverWebsocket() throws Exception {
        String namespace = "contract-ancestor-period-" + UUID.randomUUID();
        var writer = io.fluxzero.sdk.configuration.DefaultFluxzero.builder().disableShutdownHook()
                .build(client("ancestor-period-writer", namespace));
        var reader = io.fluxzero.sdk.configuration.DefaultFluxzero.builder().disableShutdownHook()
                .build(client("ancestor-period-reader", namespace));
        try {
            java.util.function.Consumer<Object> commit = command -> writer.apply(
                    fc -> fc.executeModelCommit(new io.fluxzero.sdk.common.Message(command)).join());
            commit.accept(new CreatePeriodRoot("root"));
            commit.accept(new CreatePeriodRoot("other"));
            commit.accept(new CreatePeriodChild("child", "root"));
            for (int i = 0; i < 3; i++) {
                commit.accept(new IncrementPeriodRoot("root"));
                commit.accept(new AppendPeriodRootValue("child"));
            }
            commit.accept(new MovePeriodChild("child", "other"));
            commit.accept(new AppendPeriodRootValue("child"));
            PeriodChild expected = writer.apply(
                    fc -> io.fluxzero.sdk.Fluxzero.loadModel("child", PeriodChild.class).get());
            assertEquals(2341, expected.observed());

            var relationships = reader.client().getEventStoreClient().getModelGraph(
                    io.fluxzero.common.api.modeling.GetModelGraph.ancestors(
                            List.of("child"), io.fluxzero.common.api.modeling.ModelReadBoundary.current(),
                            8, 100, 0, 0L).withSinceStateIndex(0L));
            assertEquals(0L, relationships.getSinceStateIndex());
            assertEquals(java.util.Set.of("root", "other"), relationships.getEdges().stream()
                    .map(io.fluxzero.common.api.modeling.ModelGraphEdge::getParentId)
                    .collect(java.util.stream.Collectors.toSet()));

            // The reading instance learns the parent contract, then replays every event of the child.
            reader.apply(fc -> io.fluxzero.sdk.Fluxzero.loadModel("root", PeriodRoot.class).get());
            assertEquals(expected, reader.apply(
                    fc -> io.fluxzero.sdk.Fluxzero.loadModel("child", PeriodChild.class).get()));
        } finally {
            reader.close();
            writer.close();
        }
    }

    @io.fluxzero.sdk.modeling.Model(searchable = false, name = "ContractPeriodRoot")
    record PeriodRoot(@io.fluxzero.sdk.modeling.EntityId String rootId, int value) {}
    @io.fluxzero.sdk.modeling.Model(searchable = false, name = "ContractPeriodChild")
    record PeriodChild(@io.fluxzero.sdk.modeling.EntityId String childId,
                       @io.fluxzero.sdk.modeling.Parent(value = PeriodRoot.class, pathInParent = "children")
                       String rootId, int observed) {}
    record CreatePeriodRoot(String rootId) {
        @io.fluxzero.sdk.persisting.eventsourcing.Apply PeriodRoot apply() { return new PeriodRoot(rootId, 1); }
    }
    record IncrementPeriodRoot(String rootId) {
        @io.fluxzero.sdk.persisting.eventsourcing.Apply PeriodRoot apply(PeriodRoot root) {
            return new PeriodRoot(rootId, root.value() + 1);
        }
    }
    record CreatePeriodChild(String childId, String rootId) {
        @io.fluxzero.sdk.persisting.eventsourcing.Apply PeriodChild apply() {
            return new PeriodChild(childId, rootId, 0);
        }
    }
    record MovePeriodChild(String childId, String rootId) {
        @io.fluxzero.sdk.persisting.eventsourcing.Apply PeriodChild apply(PeriodChild child) {
            return new PeriodChild(childId, rootId, child.observed());
        }
    }
    record AppendPeriodRootValue(String childId) {
        @io.fluxzero.sdk.persisting.eventsourcing.Apply PeriodChild apply(PeriodChild child, PeriodRoot root) {
            return new PeriodChild(childId, child.rootId(), child.observed() * 10 + root.value());
        }
    }

    static final class AliasParentId extends io.fluxzero.sdk.modeling.Id<AliasParent> {
        AliasParentId(String value) { super(value, "alias-parent-"); }
    }
    @io.fluxzero.sdk.modeling.Model(searchable = false)
    record AliasParent(@io.fluxzero.sdk.modeling.EntityId AliasParentId parentId) {}
    @io.fluxzero.sdk.modeling.Model(searchable = false)
    record AliasCompanion(@io.fluxzero.sdk.modeling.EntityId(prefix = "companion-")
                          @io.fluxzero.sdk.modeling.Parent(pathInParent = "companion") AliasParentId parentId,
                          @io.fluxzero.sdk.modeling.Alias String code) {}
    record CreateAliasParent(AliasParentId parentId) {
        @io.fluxzero.sdk.persisting.eventsourcing.Apply AliasParent create() { return new AliasParent(parentId); }
    }
    record CreateAliasCompanion(AliasParentId parentId, String code) {
        @io.fluxzero.sdk.persisting.eventsourcing.Apply AliasCompanion create() {
            return new AliasCompanion(parentId, code);
        }
    }

    @Test
    void supportedCompressionAlgorithmsRoundTripOverFullServer() throws Exception {
        for (CompressionAlgorithm algorithm : CompressionAlgorithm.values()) {
            WebSocketClient client = client("compression-" + algorithm, List.of(algorithm));
            try {
                String value = "compressed-" + algorithm;
                await(client.getGatewayClient(EVENT).append(STORED, message(value)));

                List<SerializedMessage> messages = client.getTrackingClient(EVENT).readFromIndex(0, 10);
                assertEquals(List.of(value), messages.stream().map(TestServerWebsocketContractTest::payload).toList());
            } finally {
                client.shutDown();
            }
        }
    }

    @Test
    void streamedJsonResponseRemainsRawBytesOverWebsocket() {
        var fixture = io.fluxzero.sdk.test.TestFixture.createAsync(
                io.fluxzero.sdk.configuration.DefaultFluxzero.builder(), client("streamed-response"),
                new StreamedResponseHandler());
        try {
            fixture.whenGet("/streamed-response")
                    .expectWebResult(r -> r.getPayload() instanceof byte[] bytes
                            && java.util.Arrays.equals(bytes, StreamedResponseHandler.BODY)
                            && "application/json".equals(r.getContentType()))
                    .expectNoErrors();
        } finally {
            fixture.getFluxzero().close();
        }
    }

    @Test
    void directGraphResponseIsJsonOverWebsocket() {
        var parentId = new WireParentId("response");
        var fixture = io.fluxzero.sdk.test.TestFixture.createAsync(
                io.fluxzero.sdk.configuration.DefaultFluxzero.builder(), client("graph-response"), new Object() {
                    @io.fluxzero.sdk.web.HandleGet("/graph-response")
                    @io.fluxzero.sdk.common.serialization.FilterContent
                    @io.fluxzero.sdk.tracking.handling.authentication.NoUserRequired
                    CompletableFuture<io.fluxzero.sdk.modeling.Graph<WireParent>> get() {
                        return CompletableFuture.completedFuture(io.fluxzero.sdk.Fluxzero.loadGraph(parentId));
                    }
                });
        try {
            fixture.givenCommands(new CreateWireParent(parentId), new CreateWireChild("remote-child", parentId))
                    .whenGet("/graph-response")
                    .expectWebResult(response -> {
                        assertEquals(200, response.getStatus());
                        com.fasterxml.jackson.databind.JsonNode body =
                                response.getPayloadAs(com.fasterxml.jackson.databind.JsonNode.class);
                        assertEquals(1, body.path("children").size());
                        assertEquals("remote-child", body.path("children").get(0).path("childId").asText());
                        assertFalse(body.has("stateIndex"));
                        return true;
                    }).expectNoErrors();
        } finally {
            fixture.getFluxzero().close();
        }
    }

    @Test
    void polymorphicParentLifecycleSurvivesWebsocketSerialization() {
        var fixture = io.fluxzero.sdk.test.TestFixture.createAsync(
                io.fluxzero.sdk.configuration.DefaultFluxzero.builder()
                        .configureGraphProjectionCompletion(io.fluxzero.sdk.modeling.GraphProjectionCompletion.AWAIT),
                client("polymorphic-parents"));
        try {
            var parent = new WireParentId("one");
            fixture.givenCommands(new CreateWireParent(parent), new CreateWireChild("wire-child", parent))
                    .whenExecuting(fc -> {
                        assertEquals(new WireChild("wire-child", parent),
                                     fc.modelRepository().load("wire-child", WireChild.class).get());
                        assertEquals(List.of(new WireChild("wire-child", parent)),
                                     io.fluxzero.sdk.Fluxzero.loadCurrentGraph(parent)
                                             .childModels("children", WireChild.class));
                    }).expectSuccessfulResult().expectNoErrors()
                    .andThen().whenCommand(new DeleteWireParent(parent)).expectSuccessfulResult().expectNoErrors()
                    .andThen().whenExecuting(fc -> {
                        assertTrue(fc.modelRepository().load("wire-child", WireChild.class).isEmpty());
                        var plan = fc.modelRepository().planDeletion(parent,
                                io.fluxzero.common.api.modeling.ModelDeletionCascade.DESCENDANTS);
                        assertEquals(Set.of(parent.toString(), "wire-child"), Set.copyOf(plan.getSampleModelIds()));
                        assertEquals(2, fc.modelRepository().deleteModel(plan).join().getDeletedModelCount());
                    }).expectSuccessfulResult().expectNoErrors();
        } finally {
            fixture.getFluxzero().close();
        }
    }

    @io.fluxzero.sdk.modeling.Model(searchable = false, name = "wire-parent", cached = false)
    record WireParent(@io.fluxzero.sdk.modeling.EntityId WireParentId id) { }

    @io.fluxzero.sdk.modeling.Model(searchable = false, name = "wire-child", cached = false)
    record WireChild(@io.fluxzero.sdk.modeling.EntityId String childId,
                     @io.fluxzero.sdk.modeling.Parent(types = WireParent.class, pathInParent = "children")
                     io.fluxzero.sdk.modeling.Id<?> parentId) { }

    static final class WireParentId extends io.fluxzero.sdk.modeling.Id<WireParent> {
        WireParentId(String value) { super(value, "wire-parent-"); }
    }

    record CreateWireParent(WireParentId id) {
        @io.fluxzero.sdk.persisting.eventsourcing.Apply WireParent create() { return new WireParent(id); }
    }

    record CreateWireChild(String childId,
                           @io.fluxzero.sdk.modeling.Parent(types = WireParent.class) io.fluxzero.sdk.modeling.Id<?> parentId) {
        @io.fluxzero.sdk.persisting.eventsourcing.Apply WireChild create() { return new WireChild(childId, parentId); }
    }

    record DeleteWireParent(WireParentId id) {
        @io.fluxzero.sdk.persisting.eventsourcing.Apply WireParent delete(WireParent parent) { return null; }
    }

    @io.fluxzero.sdk.tracking.handling.authentication.NoUserRequired
    static class StreamedResponseHandler {
        static final byte[] BODY = "{\"value\":\"streamed\"}".getBytes(UTF_8);

        @io.fluxzero.sdk.web.HandleGet("/streamed-response")
        io.fluxzero.sdk.web.WebResponse get() {
            return io.fluxzero.sdk.web.WebResponse.ok(() -> new java.io.ByteArrayInputStream(BODY),
                                                     Map.of("Content-Type", "application/json"));
        }
    }

    @Test
    void namespacesAndTopicsAreIsolatedOverFullServer() throws Exception {
        WebSocketClient namespaceA = client("namespace-a", "contract-namespace-a-" + UUID.randomUUID());
        WebSocketClient namespaceB = client("namespace-b", "contract-namespace-b-" + UUID.randomUUID());
        WebSocketClient topics = client("topics");
        try {
            await(namespaceA.getGatewayClient(EVENT).append(STORED, message("namespace-a-event")));
            await(namespaceB.getGatewayClient(EVENT).append(STORED, message("namespace-b-event")));

            assertEquals(List.of("namespace-a-event"),
                         namespaceA.getTrackingClient(EVENT).readFromIndex(0, 10).stream()
                                 .map(TestServerWebsocketContractTest::payload).toList());
            assertEquals(List.of("namespace-b-event"),
                         namespaceB.getTrackingClient(EVENT).readFromIndex(0, 10).stream()
                                 .map(TestServerWebsocketContractTest::payload).toList());

            await(topics.getGatewayClient(CUSTOM, "topic-a").append(STORED, message("topic-a-event")));
            await(topics.getGatewayClient(CUSTOM, "topic-b").append(STORED, message("topic-b-event")));

            assertEquals(List.of("topic-a-event"),
                         topics.getTrackingClient(CUSTOM, "topic-a").readFromIndex(0, 10).stream()
                                 .map(TestServerWebsocketContractTest::payload).toList());
            assertEquals(List.of("topic-b-event"),
                         topics.getTrackingClient(CUSTOM, "topic-b").readFromIndex(0, 10).stream()
                                 .map(TestServerWebsocketContractTest::payload).toList());
        } finally {
            namespaceA.shutDown();
            namespaceB.shutDown();
            topics.shutDown();
        }
    }

    @Test
    void malformedPayloadsDoNotCloseTheSessionOrBreakTheServer() throws Exception {
        String namespace = "contract-malformed-" + UUID.randomUUID();
        WebSocketClient.ClientConfig rawConfig = clientConfig("malformed-raw", namespace, List.of(CompressionAlgorithm.NONE));
        RecordingRawEndpoint rawEndpoint = new RecordingRawEndpoint();
        WebsocketSession rawSession = new JdkWebsocketConnector().connect(
                rawEndpoint,
                new WebsocketConnectionOptions(Map.of(), Map.of(), Duration.ofSeconds(5), List.of()),
                URI.create(ServiceUrlBuilder.gatewayUrl(EVENT, null, rawConfig)));
        WebSocketClient client = WebSocketClient.newInstance(rawConfig);
        try {
            rawSession.sendBinary(ByteBuffer.wrap("not json".getBytes(UTF_8)));
            rawSession.sendBinary(ByteBuffer.wrap("{\"@type\":\"notAFluxzeroRequest\"}".getBytes(UTF_8)));
            rawSession.sendPing(ByteBuffer.wrap(new byte[]{1}));
            assertTrue(rawEndpoint.awaitPong(1, TimeUnit.SECONDS));
            assertTrue(rawSession.isOpen());
            assertFalse(rawEndpoint.isClosed());
            assertNull(rawEndpoint.error());

            await(client.getGatewayClient(EVENT).append(STORED, message("after-malformed")));
            assertEquals(List.of("after-malformed"), client.getTrackingClient(EVENT).readFromIndex(0, 10).stream()
                    .map(TestServerWebsocketContractTest::payload).toList());
        } finally {
            client.shutDown();
            rawSession.close();
        }
    }

    @Test
    void lostProtectedWriteAcknowledgementIsRetriedWithoutRecreatingDroppedData() throws Exception {
        var config = clientConfig("protected-reconnect", UUID.randomUUID().toString(), null);
        WebSocketClient client = WebSocketClient.newInstance(config);
        var lostResponse = new CompletableFuture<WebsocketSession>();
        var attempts = new CopyOnWriteArrayList<Boolean>();
        try (var kv = new WebsocketKeyValueClient(ServiceUrlBuilder.keyValueUrl(config), client) {
            @Override
            protected void handleMessage(byte[] bytes, WebsocketSession session, ReceiveTiming timing) {
                if (!lostResponse.complete(session)) { super.handleMessage(bytes, session, timing); }
            }

            @Override
            protected Request adaptRequestForSession(Request request, WebsocketSession session) {
                if (request instanceof StoreProtectedValue store) { attempts.add(store.isPossibleDuplicate()); }
                return super.adaptRequestForSession(request, session);
            }

            @Override
            protected Duration retryOutstandingRequestsDelay() { return Duration.ZERO; }

            CompletableFuture<Void> retryWithoutCache(KeyValuePair pair) {
                var retry = new StoreProtectedValue("owner", pair);
                retry.markPossibleDuplicate();
                return sendCommand(retry);
            }
        }) {
            var pair = new KeyValuePair("fz-protected-1:" + UUID.randomUUID(), data("secret"));
            var stored = kv.putProtectedValue("owner", pair.getKey(), pair.getValue());
            await(lostResponse).close(new WebsocketCloseReason(WebsocketCloseReason.UNEXPECTED_CONDITION, "lost ack"));
            await(stored);
            assertEquals(List.of(false, true), attempts);
            await(kv.retryWithoutCache(pair));
            assertEquals(pair.getValue(), kv.getValue(pair.getKey()));
            await(kv.deleteValue(pair.getKey(), STORED));
            assertThrows(ExecutionException.class, () -> await(kv.retryWithoutCache(pair)));
            assertNull(kv.getValue(pair.getKey()));
        } finally {
            client.shutDown();
        }
    }

    @Test
    void pendingReadIsRetriedAfterReconnectOverFullServer() throws Exception {
        String namespace = "contract-reconnect-" + UUID.randomUUID();
        WebSocketClient.ClientConfig config = clientConfig("reconnect", namespace, null);
        WebSocketClient client = WebSocketClient.newInstance(config);
        ReconnectObservingTrackingClient tracking =
                new ReconnectObservingTrackingClient(URI.create(ServiceUrlBuilder.trackingUrl(EVENT, null, config)),
                                                     client);
        try {
            CompletableFuture<Void> trackerRequestReceived = expectTrackerRequest("reconnect-consumer", "reconnect-tracker");
            CompletableFuture<MessageBatch> read = tracking.read("reconnect-tracker", null,
                                                                 ConsumerConfiguration.builder()
                                                                         .name("reconnect-consumer")
                                                                         .maxWaitDuration(Duration.ofSeconds(30))
                                                                         .build());
            assertTrue(tracking.awaitFirstOpen(5, TimeUnit.SECONDS));
            await(trackerRequestReceived);
            assertFalse(read.isDone());

            tracking.closeFirstSession();

            assertTrue(tracking.awaitReconnect(10, TimeUnit.SECONDS));
            await(client.getGatewayClient(EVENT).append(STORED, message("after-reconnect")));

            MessageBatch batch = await(read);
            assertEquals(List.of("after-reconnect"),
                         batch.getMessages().stream().map(TestServerWebsocketContractTest::payload).toList());
        } finally {
            tracking.close();
            client.shutDown();
        }
    }

    @Test
    void gatewayAndTrackingRequestsRoundTripOverFullServer() throws Exception {
        WebSocketClient client = client("tracking");
        try {
            GatewayClient gateway = client.getGatewayClient(EVENT);
            TrackingClient tracking = client.getTrackingClient(EVENT);
            SerializedMessage largeMessage = message("large", randomBytes(96 * 1024));
            SerializedMessage smallMessage = message("small", "small-event".getBytes(UTF_8));

            await(gateway.setRetentionTime(Duration.ofMinutes(5), STORED));
            await(gateway.append(STORED, largeMessage, smallMessage));

            List<SerializedMessage> messages = tracking.readFromIndex(0, 10);
            assertEquals(2, messages.size());
            assertArrayEquals(largeMessage.getData().getValue(), messages.getFirst().getData().getValue());
            assertEquals("small-event", payload(messages.getLast()));

            String consumer = "contract-consumer";
            long lastIndex = messages.getLast().getIndex();
            await(tracking.storePosition(consumer, FULL_SEGMENT, lastIndex, STORED));
            assertPosition(lastIndex, tracking.getPosition(consumer));

            await(tracking.resetPosition(consumer, 42L, STORED));
            assertPosition(42L, tracking.getPosition(consumer));

            ClaimSegmentResult claim = await(tracking.claimSegment("tracker-1", 42L,
                                                                    ConsumerConfiguration.builder()
                                                                            .name(consumer)
                                                                            .clientControlledIndex(true)
                                                                            .maxWaitDuration(Duration.ofMillis(100))
                                                                            .build()));
            assertArrayEquals(FULL_SEGMENT, claim.getSegment());
            assertEquals(42L, claim.getPosition().lowestIndexForSegment(claim.getSegment()).orElseThrow());
            await(tracking.disconnectTracker(consumer, "tracker-1", false, STORED));
        } finally {
            client.shutDown();
        }
    }

    @Test
    void truncateCustomTopicOverFullServerClearsMessagesPositionsAndAllowsTrackingToContinue() throws Exception {
        WebSocketClient client = client("truncate-custom-topic");
        try {
            String topic = "orders-" + UUID.randomUUID();
            GatewayClient gateway = client.getGatewayClient(CUSTOM, topic);
            TrackingClient tracking = client.getTrackingClient(CUSTOM, topic);
            String consumer = "truncate-custom-topic-consumer";

            await(gateway.append(STORED, message("before-1"), message("before-2")));
            MessageBatch beforeTruncate = await(tracking.read(
                    "tracker-before", null, ConsumerConfiguration.builder().name(consumer).build()));
            assertEquals(2, beforeTruncate.getSize());
            await(tracking.storePosition(consumer, beforeTruncate.getSegment(), beforeTruncate.getLastIndex(), STORED));
            assertFalse(tracking.getPosition(consumer).isNew(FULL_SEGMENT));

            await(gateway.truncate(STORED));

            assertTrue(tracking.readFromIndex(0, 10).isEmpty());
            assertTrue(tracking.getPosition(consumer).isNew(FULL_SEGMENT));

            await(gateway.append(STORED, message("after")));
            MessageBatch afterTruncate = await(tracking.read(
                    "tracker-after", null, ConsumerConfiguration.builder().name(consumer).build()));
            assertEquals(1, afterTruncate.getSize());
            await(tracking.storePosition(consumer, afterTruncate.getSegment(), afterTruncate.getLastIndex(), STORED));
        } finally {
            client.shutDown();
        }
    }

    @Test
    void truncateCustomTopicOverFullServerDisconnectsActiveWaitingTracker() throws Exception {
        WebSocketClient client = client("truncate-custom-topic-waiting");
        try {
            String topic = "live-" + UUID.randomUUID();
            GatewayClient gateway = client.getGatewayClient(CUSTOM, topic);
            TrackingClient tracking = client.getTrackingClient(CUSTOM, topic);
            String consumer = "truncate-custom-topic-waiting-consumer";
            String trackerId = "waiting-tracker";

            CompletableFuture<Void> trackerRequestReceived = expectTrackerRequest(consumer, trackerId);
            CompletableFuture<MessageBatch> waitingBatch = tracking.read(
                    trackerId, null, ConsumerConfiguration.builder()
                            .name(consumer).maxWaitDuration(Duration.ofSeconds(30)).build());
            await(trackerRequestReceived);
            assertFalse(waitingBatch.isDone());

            await(gateway.truncate(STORED));

            MessageBatch finalBatch = await(waitingBatch);
            assertEquals(0, finalBatch.getSize());
            assertArrayEquals(new int[]{0, 0}, finalBatch.getSegment());
            assertTrue(finalBatch.isCaughtUp());

            await(gateway.append(STORED, message("after")));
            MessageBatch afterDelete = await(tracking.read(
                    "tracker-after", null, ConsumerConfiguration.builder().name(consumer).build()));
            assertEquals(1, afterDelete.getSize());
        } finally {
            client.shutDown();
        }
    }

    @Test
    void truncateEventLogOverFullServerClearsMessagesPositionsAndAllowsTrackingToContinue() throws Exception {
        WebSocketClient client = client("truncate-event-log");
        try {
            GatewayClient gateway = client.getGatewayClient(EVENT);
            TrackingClient tracking = client.getTrackingClient(EVENT);
            String consumer = "truncate-event-log-consumer";

            await(gateway.append(STORED, message("before")));
            MessageBatch beforeTruncate = await(tracking.read(
                    "tracker-before", null, ConsumerConfiguration.builder().name(consumer).build()));
            assertEquals(1, beforeTruncate.getSize());
            await(tracking.storePosition(consumer, beforeTruncate.getSegment(), beforeTruncate.getLastIndex(), STORED));

            await(gateway.truncate(STORED));

            assertTrue(tracking.readFromIndex(0, 10).isEmpty());
            assertTrue(tracking.getPosition(consumer).isNew(FULL_SEGMENT));
            await(gateway.append(STORED, message("after")));
            MessageBatch afterTruncate = await(tracking.read(
                    "tracker-after", null, ConsumerConfiguration.builder().name(consumer).build()));
            assertEquals(1, afterTruncate.getSize());
        } finally {
            client.shutDown();
        }
    }

    @Test
    void eventSourcingRequestsRoundTripOverFullServer() throws Exception {
        WebSocketClient client = WebSocketClient.newInstance(
                clientConfig("event-sourcing", "contract-event-sourcing-" + UUID.randomUUID(), null)
                        .toBuilder().aggregateHistoryMaxFetchBytes(5L).build());
        try {
            EventStoreClient eventStore = client.getEventStoreClient();
            String aggregateId = "aggregate-" + UUID.randomUUID();
            List<SerializedMessage> events = List.of(message("event-1"), message("event-2"));

            await(eventStore.storeEvents(aggregateId, events, true, STORED));

            AggregateEventStream<SerializedMessage> stream = eventStore.getEvents(aggregateId, -1L, 10);
            assertEquals(List.of("event-1", "event-2"), stream.map(TestServerWebsocketContractTest::payload).toList());
            assertEquals(1L, stream.getLastSequenceNumber().orElseThrow());

            String boundedAggregateId = "bounded-aggregate-" + UUID.randomUUID();
            List<SerializedMessage> boundedEvents = List.of(
                    message("large", new byte[8]), message("small-1", new byte[3]),
                    message("small-2", new byte[3]));
            await(eventStore.storeEvents(boundedAggregateId, boundedEvents, true, STORED));
            AggregateEventStream<SerializedMessage> boundedStream = eventStore.getEvents(
                    boundedAggregateId, -1L, 2);
            assertEquals(boundedEvents.subList(0, 2), boundedStream.toList());
            assertEquals(1L, boundedStream.getLastSequenceNumber().orElseThrow());

            Relationship stale = relationship("stale-entity", aggregateId, "ContractAggregate");
            Relationship fresh = relationship("fresh-entity", aggregateId, "ContractAggregate");
            await(eventStore.updateRelationships(new UpdateRelationships(Set.of(stale), Set.of(), STORED)));
            assertEquals(Map.of(aggregateId, "ContractAggregate"), eventStore.getAggregatesFor("stale-entity"));

            await(eventStore.repairRelationships(
                    new RepairRelationships(aggregateId, "ContractAggregate", Set.of("fresh-entity"), STORED)));
            assertTrue(eventStore.getAggregatesFor("stale-entity").isEmpty());
            assertEquals(Map.of(aggregateId, "ContractAggregate"), eventStore.getAggregatesFor("fresh-entity"));
            assertEquals(List.of(fresh), eventStore.getRelationships("fresh-entity"));

            await(eventStore.deleteEvents(aggregateId, STORED));
            assertTrue(eventStore.getEvents(aggregateId).toList().isEmpty());
        } finally {
            client.shutDown();
        }
    }

    @Test
    void materializedModelGraphRoundTripsOverFullServer()
            throws Exception {
        WebSocketClient client =
                client(
                        "model-graph",
                        "model-graph-"
                        + UUID.randomUUID());
        try {
            EventStoreClient eventStore =
                    client.getEventStoreClient();
            SearchClient search =
                    client.getSearchClient();
            String rootId =
                    "root-" + UUID.randomUUID();
            String childId =
                    "child-" + UUID.randomUUID();
            String roots =
                    "roots-" + UUID.randomUUID();
            String projection =
                    "root-graphs-"
                    + UUID.randomUUID();
            String rootType =
                    "ContractRoot";
            await(eventStore
                          .registerModelGraphProjection(
                                  new RegisterModelGraphProjection(
                                          new ModelGraphProjectionConfiguration(
                                                  rootType,
                                                  roots,
                                                  projection,
                                                  ModelGraphComposition
                                                          .builder()
                                                          .build(),
                                                  List.of(new ModelGraphProjectionConfiguration.ModelRevision(
                                                          rootType, 0)),
                                                  List.of(), true),
                                          true)));

            ModelCommitTarget root =
                    modelTarget(
                            rootId, rootType,
                            new ModelDocumentMutation(
                                    roots,
                                    structuredDocument(
                                            rootId,
                                            roots,
                                            "name",
                                            "root")),
                            List.of());
            CommitModelsResult rootResult =
                    await(eventStore
                                  .commitModels(
                                          modelCommit(
                                                  "create-root-"
                                                  + UUID.randomUUID(),
                                                  -1L,
                                                  root)));
            var rootDocument = search.fetchModelDocument(
                    new GetDocument(rootId, roots));
            assertEquals(rootId, rootDocument.getDocument().getId());
            assertEquals(
                    rootResult.getUpdates().getFirst().getStateIndex(),
                    rootDocument.getModelHead().getStateIndex());
            var rootChange = eventStore.getModelChange(
                    new GetModelChange(rootResult.getCommitId(), 0));
            assertEquals(rootResult.getCommitId(), rootChange.getCommitId());
            assertEquals(rootResult.getUpdates().getFirst().getStateIndex(), rootChange.getStateIndex());
            assertEquals(rootId, rootChange.getTargets().getFirst().getModelId());
            assertEquals(rootType, rootChange.getTargets().getFirst().getModelType());

            ModelCommitTarget child =
                    modelTarget(
                            childId,
                            "ContractChild",
                            new ModelDocumentMutation(
                                    ModelDocumentMutation.privateModelDocumentCollection(
                                            "ContractChild"),
                                    structuredDocument(
                                            childId,
                                            ModelDocumentMutation.privateModelDocumentCollection(
                                                    "ContractChild"),
                                            "name",
                                            "child")),
                            List.of(
                                    ModelRelationship
                                            .builder()
                                            .parentId(
                                                    rootId)
                                            .parentType(
                                                    rootType)
                                            .path(
                                                    "children")
                                            .build()));
            CommitModelsResult childResult =
                    await(eventStore
                                  .commitModels(
                                          modelCommit(
                                                  "create-child-"
                                                  + UUID.randomUUID(),
                                                  rootResult
                                                          .getUpdates()
                                                          .getLast()
                                                          .getStateIndex(),
                                                  child)));
            await(eventStore
                          .awaitModelGraphProjection(
                                  new AwaitModelGraphProjection(
                                          projection,
                                          childResult
                                                  .getUpdates()
                                                  .getLast()
                                                  .getStateIndex(),
                                          List.of(
                                                  childId))));

            SerializedDocument graph =
                    search.search(
                                    SearchDocuments.builder()
                                            .query(
                                                    SearchQuery
                                                            .builder()
                                                            .collection(
                                                                    projection)
                                                            .build())
                                            .build(),
                                    10)
                            .map(SearchHit::getValue)
                            .findFirst()
                            .orElseThrow();
            assertEquals(
                    "child",
                    graph.deserializeDocument()
                            .getEntryAtPath(
                                    "children/0/name")
                            .orElseThrow()
                            .getValue());
        } finally {
            client.shutDown();
        }
    }

    @Test
    void modelMigrationInspectionAndAdoptionRoundTripOverFullServer() throws Exception {
        WebSocketClient client = client("model-migration");
        try {
            EventStoreClient eventStore = client.getEventStoreClient();
            SearchClient search = client.getSearchClient();
            String modelId = "migration-" + UUID.randomUUID();
            String collection = "migration-models-" + UUID.randomUUID();
            await(client.getGatewayClient(EVENT).append(STORED, message("legacy-source")));
            SerializedMessage sourceEvent = client.getTrackingClient(EVENT).readFromIndex(0L, 1).getFirst();
            ModelCommitTarget target = modelTarget(
                    modelId, "MigrationContractModel",
                    new ModelDocumentMutation(
                            collection,
                            structuredDocument(modelId, collection, "name", "migrated")),
                    List.of());
            CommitModelsResult commit = await(eventStore.commitModels(
                    modelMigrationCommit(sourceEvent, target)));
            long stateIndex = commit.getUpdates().getFirst().getStateIndex();

            var migrations = search.getModelMigrations(new GetModelMigrations(10));
            assertEquals(List.of(modelId), migrations.getMigrations().stream()
                    .map(head -> head.getModelId()).toList());
            var migration = search.getModelMigration(new GetModelMigration(modelId, collection));
            assertNull(migration.getProductionDocument());
            assertEquals("migrated", migration.getMigratedDocument().deserializeDocument()
                    .getEntryAtPath("name").orElseThrow().getValue());
            assertEquals(stateIndex, migration.getMigratedHead().getStateIndex());

            await(search.adoptModelMigration(new AdoptModelMigration(
                    modelId, collection, null, stateIndex, STORED)));

            assertTrue(search.getModelMigrations(new GetModelMigrations(10)).getMigrations().isEmpty());
            var adopted = search.getModelMigration(new GetModelMigration(modelId, collection));
            assertEquals("migrated", adopted.getProductionDocument().deserializeDocument()
                    .getEntryAtPath("name").orElseThrow().getValue());
            assertNull(adopted.getMigratedHead());
        } finally {
            client.shutDown();
        }
    }

    @Test
    void keyValueAndSchedulingRequestsRoundTripOverFullServer() throws Exception {
        WebSocketClient client = client("key-value-scheduling");
        try {
            KeyValueClient keyValue = client.getKeyValueClient();
            String key = "key-" + UUID.randomUUID();

            await(keyValue.putValue(key, data("first-value"), STORED));
            assertEquals("first-value", value(keyValue.getValue(key)));
            assertFalse(await(keyValue.putValueIfAbsent(key, data("second-value"))));
            assertEquals("first-value", value(keyValue.getValue(key)));

            String absentKey = key + "-absent";
            assertTrue(await(keyValue.putValueIfAbsent(absentKey, data("absent-value"))));
            assertEquals("absent-value", value(keyValue.getValue(absentKey)));

            await(keyValue.deleteValue(key, STORED));
            assertNull(keyValue.getValue(key));

            SchedulingClient scheduling = client.getSchedulingClient();
            String scheduleId = "schedule-" + UUID.randomUUID();
            SerializedSchedule schedule = new SerializedSchedule(
                    scheduleId, Instant.now().plusSeconds(60).toEpochMilli(), message("scheduled-command"), false);
            await(scheduling.schedule(STORED, schedule));
            assertEquals(scheduleId, scheduling.getSchedule(scheduleId).getScheduleId());

            await(scheduling.cancelSchedule(scheduleId, STORED));
            assertNull(scheduling.getSchedule(scheduleId));
        } finally {
            client.shutDown();
        }
    }

    @Test
    void ownedSchedulingBindsAndCancelsThroughWebsocket() throws Exception {
        WebSocketClient client = client("owned-scheduling");
        try {
            var events = client.getEventStoreClient();
            var target = ModelCommitTarget.builder().modelId("parent").modelType("Parent")
                    .storeEvent(true).updateState(true).build();
            var created = await(events.commitModels(modelCommit("create-parent", -1, target)));
            var scheduling = client.getSchedulingClient();
            var schedule = new SerializedSchedule("owned", Instant.now().plusSeconds(60).toEpochMilli(),
                                                  message("tick"), false);
            await(scheduling.scheduleWithParents(STORED, List.of("parent"), schedule));
            assertEquals(schedule.getMessage().getMessageId(), scheduling.getSchedule("owned").getMessage().getMessageId());
            var deleted = await(events.commitModels(modelCommit("delete-parent", created.getUpdates().getFirst().getStateIndex(),
                    target.toBuilder().delete(true).updateRelationships(true).relationships(List.of()).build())));
            assertTrue(deleted.getConflicts().isEmpty());
            assertNull(scheduling.getSchedule("owned"));
        } finally {
            client.shutDown();
        }
    }

    @Test
    void searchRequestsRoundTripOverFullServer() throws Exception {
        WebSocketClient client = client("search");
        try {
            SearchClient search = client.getSearchClient();
            String collection = "collection-" + UUID.randomUUID();
            String movedCollection = collection + "-moved";
            String auditTrail = collection + "-audit";
            String retained = collection + "-retained";
            SearchQuery query = SearchQuery.builder().collection(collection).build();
            SerializedDocument doc1 = document("doc-1", collection, "alpha", Set.of(new FacetEntry("kind", "primary")));
            SerializedDocument doc2 = document("doc-2", collection, "beta", Set.of(new FacetEntry("kind", "primary")));

            await(search.index(List.of(doc1, doc2), STORED, false));

            assertEquals(List.of(new SearchCollection(collection, regular)), search.getSearchCollections());

            assertTrue(search.documentExists(new HasDocument("doc-1", collection)));
            assertEquals("doc-1", search.fetch(new GetDocument("doc-1", collection)).orElseThrow().getId());

            await(search.setCollectionRetention(new SetCollectionRetention(retained, 60L, List.of(), STORED)));
            await(search.index(List.of(
                    document("expired", retained, "alpha", Set.of()).toBuilder().timestamp(1L).end(1L).build(),
                    document("open", retained, "alpha", Set.of()).toBuilder().end(null).build()), STORED, false));
            assertFalse(search.documentExists(new HasDocument("expired", retained)));
            assertTrue(search.documentExists(new HasDocument("open", retained)));
            await(search.deleteCollection(retained, STORED));

            assertEquals(2, search.fetch(new GetDocuments(List.of("doc-1", "doc-2", "missing"), collection)).size());
            assertEquals(List.of("doc-1", "doc-2"), search.search(SearchDocuments.builder().query(query).build(), 100)
                    .map(SearchHit::getValue).map(SerializedDocument::getId).sorted().toList());
            assertEquals(2, search.fetchFacetStats(query).stream()
                    .filter(s -> "kind".equals(s.getName()) && "primary".equals(s.getValue()))
                    .findFirst().orElseThrow().getCount());

            await(search.createAuditTrail(new CreateAuditTrail(auditTrail, 60L, STORED)));
            assertEquals(List.of(new SearchCollection(collection, regular)), search.getSearchCollections());
            await(search.index(List.of(document("audit-1", auditTrail, "audit", Set.of())), STORED, false));
            assertEquals(List.of(new SearchCollection(collection, regular),
                                 new SearchCollection(auditTrail, SearchCollectionType.auditTrail)),
                         search.getSearchCollections());
            await(search.move("doc-1", collection, movedCollection, STORED));
            assertFalse(search.documentExists(new HasDocument("doc-1", collection)));
            assertTrue(search.documentExists(new HasDocument("doc-1", movedCollection)));

            await(search.bulkUpdate(List.of(
                    DocumentUpdate.builder().type(index).id("doc-3").collection(collection)
                            .object(document("doc-3", collection, "gamma", Set.of())).build(),
                    DocumentUpdate.builder().type(delete).id("doc-2").collection(collection).build()), STORED));
            assertTrue(search.documentExists(new HasDocument("doc-3", collection)));
            assertFalse(search.documentExists(new HasDocument("doc-2", collection)));

            await(search.deleteCollection(movedCollection, STORED));
            assertFalse(search.documentExists(new HasDocument("doc-1", movedCollection)));
            assertFalse(search.getSearchCollections().contains(new SearchCollection(movedCollection, regular)));
        } finally {
            client.shutDown();
        }
    }

    @Test
    void auditTrailFromPropertyDoesNotOccupyResultCallbacks() throws Exception {
        try (var app = DefaultFluxzero.builder().disableShutdownHook()
                .replacePropertySource(existing -> name -> name.equals("fluxzero.search.storage.logins")
                        ? "auditTrail" : existing.get(name)).build(client("audit-trail-callbacks"))) {
            var store = app.documentStore();
            // more callbacks than can run at the same time, which all do the first write to the audit trail
            var writes = IntStream.range(0, 40).mapToObj(
                    i -> store.index("first", "first-" + i, "ordinary").thenCompose(
                            ignored -> store.index("login", "login-" + i, "logins"))).toList();
            await(CompletableFuture.allOf(writes.toArray(CompletableFuture<?>[]::new)));
            assertEquals(40, store.search("logins").count());
            assertTrue(store.getSearchCollections().contains(
                    new SearchCollection("logins", SearchCollectionType.auditTrail)));
        }
    }

    private static WebSocketClient client(String testName) {
        return client(testName, "contract-" + testName + "-" + UUID.randomUUID(), null);
    }

    private static WebSocketClient client(String testName, List<CompressionAlgorithm> compressionAlgorithms) {
        return client(testName, "contract-" + testName + "-" + UUID.randomUUID(), compressionAlgorithms);
    }

    private static WebSocketClient client(String testName, String namespace) {
        return client(testName, namespace, null);
    }

    private static WebSocketClient client(String testName, String namespace,
                                          List<CompressionAlgorithm> compressionAlgorithms) {
        return WebSocketClient.newInstance(clientConfig(testName, namespace, compressionAlgorithms));
    }

    private static WebSocketClient.ClientConfig clientConfig(String testName, String namespace,
                                                             List<CompressionAlgorithm> compressionAlgorithms) {
        String uniqueId = testName + "-" + UUID.randomUUID();
        var builder = WebSocketClient.ClientConfig.builder()
                .runtimeBaseUrl("ws://127.0.0.1:" + port)
                .namespace(namespace)
                .name("TestServer contract " + testName)
                .id("contract-client-" + uniqueId)
                .disableMetrics(true)
                .eventSourcingSessions(1)
                .keyValueSessions(1)
                .searchSessions(1);
        if (compressionAlgorithms != null) {
            builder.supportedCompressionAlgorithms(compressionAlgorithms);
        }
        return builder.build();
    }

    private static int localPort(Server server) {
        for (var connector : server.getConnectors()) {
            if (connector instanceof ServerConnector serverConnector) {
                int localPort = serverConnector.getLocalPort();
                if (localPort > 0) {
                    return localPort;
                }
            }
        }
        throw new IllegalStateException("Started test server has no bound local port");
    }

    @Test
    void documentConsumerStartedAfterIndexingReceivesStoredUpdate() throws Exception {
        WebSocketClient client = WebSocketClient.newInstance(clientConfig(
                "late-document-reader", "late-document-reader-" + UUID.randomUUID(), null));
        try {
            await(client.getSearchClient().index(List.of(document("id", "late-documents", "stored", Set.of())),
                                                STORED, false));
            TrackingClient tracking = client.getTrackingClient(io.fluxzero.common.MessageType.DOCUMENT,
                                                               "late-documents");
            MessageBatch batch = await(tracking.read("late-reader", null, ConsumerConfiguration.builder()
                    .name("late-reader").minIndex(0L).maxWaitDuration(Duration.ZERO).build()));
            assertEquals(List.of("stored"), batch.getMessages().stream()
                    .map(TestServerWebsocketContractTest::payload).toList());
        } finally {
            client.shutDown();
        }
    }

    private static SerializedMessage message(String value) {
        return message(value, value.getBytes(UTF_8));
    }

    private static SerializedMessage message(String id, byte[] value) {
        return new SerializedMessage(new Data<>(value, String.class.getName(), 0, "text/plain"),
                                     Metadata.empty(), id + "-" + UUID.randomUUID(), Instant.now().toEpochMilli());
    }

    private static ModelCommitTarget modelTarget(
            String modelId,
            String modelType,
            ModelDocumentMutation document,
            List<ModelRelationship> relationships) {
        return ModelCommitTarget.builder()
                .modelId(modelId)
                .modelType(modelType)
                .storeEvent(true)
                .updateState(true)
                .document(document)
                .updateRelationships(true)
                .relationships(relationships)
                .build();
    }

    private static CommitModels modelCommit(
            String commitId,
            long readStateIndex,
            ModelCommitTarget target) {
        return new CommitModels(
                commitId,
                readStateIndex,
                List.of(target.getModelId()),
                List.of(
                        ModelCommitStep.builder()
                                .event(
                                        message(commitId))
                                .targets(
                                        List.of(target))
                                .build()),
                ModelConflictPolicy.ACCEPT,
                STORED, true);
    }

    private static CommitModels modelMigrationCommit(
            SerializedMessage sourceEvent,
            ModelCommitTarget target) {
        return new CommitModels(
                sourceEvent.getMessageId(),
                -1L,
                List.of(target.getModelId()),
                List.of(ModelCommitStep.builder()
                                .event(sourceEvent)
                                .targets(List.of(target))
                                .build()),
                ModelConflictPolicy.ACCEPT,
                STORED, true, true);
    }

    private static SerializedDocument structuredDocument(
            String id,
            String collection,
            String path,
            String value) {
        return new SerializedDocument(
                Document.builder()
                        .id(id)
                        .type("ContractDocument")
                        .collection(collection)
                        .timestamp(Instant.now())
                        .entries(
                                Map.of(
                                        new Document.Entry(
                                                TEXT,
                                                value),
                                        List.of(
                                                new Document.Path(
                                                        path))))
                        .summary(() -> value)
                        .build());
    }

    private static SerializedDocument document(String id, String collection, String value, Set<FacetEntry> facets) {
        return new SerializedDocument(id, Instant.now().toEpochMilli(), null, collection, data(value), value, facets,
                                      Set.of());
    }

    private static Data<byte[]> data(String value) {
        return new Data<>(value.getBytes(UTF_8), String.class.getName(), 0, "text/plain");
    }

    private static String value(Data<byte[]> data) {
        return new String(data.getValue(), UTF_8);
    }

    private static String payload(SerializedMessage message) {
        return value(message.getData());
    }

    private static byte[] randomBytes(int size) {
        byte[] bytes = new byte[size];
        new Random(1234L).nextBytes(bytes);
        return bytes;
    }

    private static Relationship relationship(String entityId, String aggregateId, String aggregateType) {
        return Relationship.builder().entityId(entityId).aggregateId(aggregateId).aggregateType(aggregateType).build();
    }

    private static <T> T await(CompletableFuture<T> future) throws Exception {
        return future.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
    }

    private static CompletableFuture<Void> expectTrackerRequest(String consumer, String trackerId) {
        CompletableFuture<Void> result = new CompletableFuture<>();
        CompletableFuture<Void> existing = pendingTrackerRequests.putIfAbsent(trackerKey(consumer, trackerId), result);
        if (existing != null) {
            throw new IllegalStateException("Already waiting for tracker request " + consumer + "/" + trackerId);
        }
        return result;
    }

    private static void onTrackerRequest(Tracker tracker) {
        CompletableFuture<Void> request = pendingTrackerRequests.remove(
                trackerKey(tracker.getConsumerName(), tracker.getTrackerId()));
        if (request != null) {
            request.complete(null);
        }
    }

    private static String trackerKey(String consumer, String trackerId) {
        return consumer + '\0' + trackerId;
    }

    private static void assertPosition(long expectedIndex, Position position) {
        assertEquals(expectedIndex, position.lowestIndexForSegment(FULL_SEGMENT).orElseThrow());
    }

    private static class RecordingRawEndpoint implements WebsocketEndpoint {
        private final CountDownLatch closed = new CountDownLatch(1);
        private final CountDownLatch pong = new CountDownLatch(1);
        private final AtomicReference<Throwable> error = new AtomicReference<>();

        @Override
        public void onOpen(WebsocketSession session) {
        }

        @Override
        public void onMessage(byte[] bytes, WebsocketSession session) {
        }

        @Override
        public void onPong(ByteBuffer data, WebsocketSession session) {
            pong.countDown();
        }

        @Override
        public void onClose(WebsocketSession session, WebsocketCloseReason closeReason) {
            closed.countDown();
        }

        @Override
        public void onError(WebsocketSession session, Throwable error) {
            this.error.set(error);
        }

        boolean awaitPong(long timeout, TimeUnit unit) throws InterruptedException {
            return pong.await(timeout, unit);
        }

        boolean isClosed() {
            return closed.getCount() == 0;
        }

        Throwable error() {
            return error.get();
        }
    }

    private static class ReconnectObservingTrackingClient extends io.fluxzero.sdk.tracking.client.WebsocketTrackingClient {
        private final CountDownLatch firstOpen = new CountDownLatch(1);
        private final CountDownLatch reconnected = new CountDownLatch(1);
        private final AtomicReference<WebsocketSession> firstSession = new AtomicReference<>();

        ReconnectObservingTrackingClient(URI endpoint, WebSocketClient client) {
            super(endpoint, client, EVENT, null, false);
        }

        @Override
        public void onOpen(WebsocketSession session) {
            super.onOpen(session);
            if (firstSession.compareAndSet(null, session)) {
                firstOpen.countDown();
            } else {
                reconnected.countDown();
            }
        }

        void closeFirstSession() throws Exception {
            firstSession.get().close(
                    new WebsocketCloseReason(WebsocketCloseReason.UNEXPECTED_CONDITION, "reconnect test close"));
        }

        boolean awaitFirstOpen(long timeout, TimeUnit unit) throws InterruptedException {
            return firstOpen.await(timeout, unit);
        }

        boolean awaitReconnect(long timeout, TimeUnit unit) throws InterruptedException {
            return reconnected.await(timeout, unit);
        }

        @Override
        protected Duration retryOutstandingRequestsDelay() {
            return Duration.ZERO;
        }
    }

}
