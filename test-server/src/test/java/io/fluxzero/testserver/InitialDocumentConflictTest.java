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

package io.fluxzero.testserver;

import io.fluxzero.common.api.modeling.ModelConflictPolicy;
import io.fluxzero.common.api.search.GetDocument;
import io.fluxzero.common.application.SimplePropertySource;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.configuration.DefaultFluxzero;
import io.fluxzero.sdk.configuration.client.WebSocketClient;
import io.fluxzero.sdk.modeling.EntityId;
import io.fluxzero.sdk.modeling.EventPublication;
import io.fluxzero.sdk.modeling.Graph;
import io.fluxzero.sdk.modeling.Id;
import io.fluxzero.sdk.modeling.Model;
import io.fluxzero.sdk.modeling.ModelCommitConflictException;
import io.fluxzero.sdk.modeling.ModelPersistence;
import io.fluxzero.sdk.modeling.Parent;
import io.fluxzero.sdk.persisting.eventsourcing.Apply;
import io.fluxzero.sdk.persisting.eventsourcing.InterceptApply;
import io.fluxzero.sdk.persisting.search.client.SearchClient;
import io.fluxzero.sdk.publishing.routing.RoutingKey;
import jakarta.annotation.Nullable;
import org.eclipse.jetty.server.Server;
import org.eclipse.jetty.server.ServerConnector;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.net.InetSocketAddress;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static io.fluxzero.common.ObjectUtils.unwrapException;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Timeout(30)
@Execution(ExecutionMode.SAME_THREAD)
class InitialDocumentConflictTest {
    private static Server server;
    private static int port;

    @BeforeAll
    static void startServer() {
        server = TestServer.startServer(new InetSocketAddress("127.0.0.1", 0));
        port = ((ServerConnector) server.getConnectors()[0]).getLocalPort();
    }

    @AfterAll
    static void stopServer() throws Exception {
        server.stop();
        server.join();
    }

    @ParameterizedTest(name = "defaults={0}, read phase={1}")
    @CsvSource({"2026.08.04, IDENTITY", "2026.08.04, PINNED_GRAPH",
                "2026.12.21, IDENTITY", "2026.12.21, PINNED_GRAPH"})
    void documentReplacementBeforeAndAfterPinningTheGraph(String defaults, ReadPhase phase)
            throws Exception {
        String namespace = "initial-document-conflict-" + UUID.randomUUID();
        var gate = new DocumentGate(config(namespace, "later-writer"), phase);
        var itemId = new ItemId("sample");
        try (Fluxzero writer = application(WebSocketClient.newInstance(config(namespace, "writer")), defaults);
             Fluxzero laterWriter = application(gate, defaults);
             var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            apply(writer, new Changed(itemId, -1));
            apply(writer, new RecordValue(itemId, 0));

            // Hold the real document request before delegation, without replacing any storage response.
            var later = executor.submit(() -> apply(laterWriter, new RecordValue(itemId, 2)));
            try {
                if (!gate.reached.await(10, TimeUnit.SECONDS)) {
                    later.get(1, TimeUnit.SECONDS);
                    throw new AssertionError("Expected document read phase was not reached: " + phase);
                }
                apply(writer, new RecordValue(itemId, 1));
            } finally {
                gate.resume.countDown();
            }
            assertTrue(gate.intercepted.get());
            if (phase == ReadPhase.PINNED_GRAPH) {
                var failure = assertThrows(ExecutionException.class, () -> later.get(10, TimeUnit.SECONDS));
                var conflict = assertInstanceOf(ModelCommitConflictException.class, unwrapException(failure));
                assertNull(conflict.getResult());
                assertEquals("reading:sample", conflict.getReadConflict().modelId());
            } else {
                later.get(10, TimeUnit.SECONDS);
            }

            int expected = phase == ReadPhase.IDENTITY ? 2 : 1;
            try (Fluxzero verifier = application(WebSocketClient.newInstance(config(namespace, "verifier")), defaults)) {
                assertEquals(new Item(itemId, expected), verifier.apply(fc -> Fluxzero.loadCurrentGraph(itemId).get()));
                assertEquals(new Reading(itemId, expected),
                             verifier.apply(fc -> Fluxzero.loadCurrentGraph(itemId, Reading.class).get()));
            }
        }
    }

    private static WebSocketClient.ClientConfig config(String namespace, String name) {
        return WebSocketClient.ClientConfig.builder().name(name).namespace(namespace)
                .runtimeBaseUrl("ws://127.0.0.1:" + port).disableMetrics(true).build();
    }

    private static Fluxzero application(WebSocketClient client, String defaults) {
        var app = DefaultFluxzero.builder().disableKeepalive().disableShutdownHook()
                .disableApplicationLifecycleMetrics()
                .replacePropertySource(ignored -> new SimplePropertySource(Map.of("fluxzero.defaults.version", defaults)))
                .build(client);
        app.registerHandlers(Item.class, Reading.class, RecordValue.class, Changed.class);
        return app;
    }

    private static void apply(Fluxzero app, Object action) {
        app.execute(fc -> Fluxzero.assertAndApply(action));
    }

    static final class ItemId extends Id<Item> {
        public ItemId(String value) {
            super(value);
        }
    }

    @Model(name = "InitialDocumentConflictTest.Item",
           persistence = {ModelPersistence.EVENT_SOURCED, ModelPersistence.DOCUMENT},
           conflictPolicy = ModelConflictPolicy.RETRY)
    record Item(@EntityId ItemId itemId, int version) {
    }

    @Model(name = "InitialDocumentConflictTest.Reading",
           persistence = ModelPersistence.DOCUMENT, eventPublication = EventPublication.NEVER,
           conflictPolicy = ModelConflictPolicy.RETRY)
    record Reading(@EntityId(prefix = "reading:") @Parent(propagateSearch = false) ItemId itemId, int version) {
    }

    record Changed(@RoutingKey ItemId itemId, int version) {
        @Apply
        Item apply(@Nullable Item current) {
            return new Item(itemId, version);
        }
    }

    record RecordValue(@RoutingKey ItemId itemId, int version) {
        @InterceptApply
        Object decide(Graph<Item> item, Graph<Reading> reading) {
            if (item.get() == null) {
                throw new IllegalStateException("Missing item");
            }
            if (reading.get() != null && reading.get().version() >= version) {
                return List.of();
            }
            return List.of(new Changed(itemId, version), reading.update(current -> new Reading(itemId, version)));
        }
    }

    private enum ReadPhase {
        IDENTITY, PINNED_GRAPH;

        boolean matchesCurrentRead() {
            // Select the SDK's pinned Graph-value phase, rather than the ordinal of a storage request.
            boolean resolvingGraph = StackWalker.getInstance().walk(frames -> frames.anyMatch(frame ->
                    frame.getClassName().equals("io.fluxzero.sdk.modeling.ModelPipeline$CommitLoader")
                    && frame.getMethodName().equals("resolveGraph")));
            return resolvingGraph == (this == PINNED_GRAPH);
        }
    }

    private static class DocumentGate extends WebSocketClient {
        private final ReadPhase phase;
        private final CountDownLatch reached = new CountDownLatch(1);
        private final CountDownLatch resume = new CountDownLatch(1);
        private final AtomicBoolean intercepted = new AtomicBoolean();

        private DocumentGate(ClientConfig config, ReadPhase phase) {
            super(config, null);
            this.phase = phase;
        }

        @Override
        protected SearchClient createSearchClient() {
            SearchClient delegate = super.createSearchClient();
            return (SearchClient) Proxy.newProxyInstance(SearchClient.class.getClassLoader(),
                    new Class<?>[]{SearchClient.class}, (proxy, method, arguments) -> {
                        if (method.getName().equals("fetchModelDocument")
                            && "reading:sample".equals(((GetDocument) arguments[0]).getId())
                            && phase.matchesCurrentRead()
                            && intercepted.compareAndSet(false, true)) {
                            reached.countDown();
                            if (!resume.await(10, TimeUnit.SECONDS)) {
                                throw new AssertionError("Concurrent writer did not release the document read");
                            }
                        }
                        try {
                            return method.invoke(delegate, arguments);
                        } catch (InvocationTargetException e) {
                            throw e.getCause();
                        }
                    });
        }
    }
}
