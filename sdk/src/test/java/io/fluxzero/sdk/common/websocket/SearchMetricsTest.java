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

package io.fluxzero.sdk.common.websocket;

import io.fluxzero.common.api.Data;
import io.fluxzero.common.api.Metadata;
import io.fluxzero.common.api.Request;
import io.fluxzero.common.api.search.CollectionSearchRequest;
import io.fluxzero.common.api.search.DocumentReference;
import io.fluxzero.common.search.Document;
import io.fluxzero.common.serialization.JsonUtils;
import io.fluxzero.common.api.search.SearchDocuments;
import io.fluxzero.common.api.search.SearchDocumentsResult;
import io.fluxzero.common.api.search.SearchQuery;
import io.fluxzero.common.api.search.SerializedDocument;
import io.fluxzero.common.serialization.compression.CompressionAlgorithm;
import io.fluxzero.common.websocket.WebSocketTransportCodecs;
import io.fluxzero.common.websocket.WebSocketTransportFormat;
import io.fluxzero.sdk.common.Message;
import io.fluxzero.sdk.configuration.client.WebSocketClient;
import io.fluxzero.sdk.test.TestFixture;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.net.URI;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.*;

class SearchMetricsTest {
    @ParameterizedTest
    @CsvSource({"false,false", "false,true", "true,false", "true,true"})
    void compactRequestAndResponseMetricsPreserveWirePayloadAndCorrelation(boolean wrapped, boolean async)
            throws Exception {
        var document = new SerializedDocument("last-id", 1L, 2L, "records",
                new Data<>(new byte[1024 * 1024], "Record", 0), null, Set.of(), Set.of());
        var cursor = new DocumentReference("last-id", Instant.ofEpochMilli(1), Instant.ofEpochMilli(2),
                "records", Map.of("rank", new Document.Entry(Document.EntryType.TEXT, "rank-value")),
                Map.of("rank", "index-value"));
        var search = SearchDocuments.builder().query(SearchQuery.builder().collection("records").build())
                .lastHit(cursor).maxSize(2).sorting(List.of("rank")).build();
        Request request = wrapped ? new CollectionSearchRequest(search) : search;
        var response = new SearchDocumentsResult(request.getRequestId(), List.of(document));
        var session = mock(WebsocketSession.class);
        when(session.isOpen()).thenReturn(true);
        when(session.getUserProperties()).thenReturn(new HashMap<>(Map.of(
                AbstractWebsocketClient.SELECTED_COMPRESSION_ALGORITHM_USER_PROPERTY, CompressionAlgorithm.NONE,
                AbstractWebsocketClient.SELECTED_TRANSPORT_FORMAT_USER_PROPERTY, WebSocketTransportFormat.JSON)));
        when(session.getRequestURI()).thenReturn(URI.create("ws://localhost"));
        var application = WebSocketClient.newInstance(WebSocketClient.ClientConfig.builder()
                .runtimeBaseUrl("ws://localhost").name("search-metrics").build());
        try (var client = new AbstractWebsocketClient(mock(WebsocketConnector.class), URI.create("ws://localhost"),
                application, true, Duration.ofSeconds(2), AbstractWebsocketClient.defaultObjectMapper, 1) {
            @Override
            protected WebsocketSession connectToServer(WebsocketConnector connector, URI uri,
                                                         WebsocketSession previous) {
                return session;
            }
            @Override
            protected String getNegotiatedSessionId(WebsocketSession ignored) {
                return "search-session";
            }
        }) {
            var codec = WebSocketTransportCodecs.json(AbstractWebsocketClient.defaultObjectMapper);
            when(session.sendBinaryAsync(any(), anyInt())).thenAnswer(call -> {
                ByteBuffer buffer = call.getArgument(0);
                byte[] bytes = new byte[buffer.remaining()];
                buffer.get(bytes);
                var wireRequest = (Request) codec.decode(bytes);
                var wireSearch = wireRequest instanceof CollectionSearchRequest envelope
                        ? (SearchDocuments) envelope.getSearch() : (SearchDocuments) wireRequest;
                assertEquals(cursor, wireSearch.getLastHit());
                assertEquals(search.getSorting(), wireSearch.getSorting());
                assertEquals(search.getMaxSize(), wireSearch.getMaxSize());
                client.onMessage(codec.encode(response), session);
                return CompletableFuture.completedFuture(null);
            });
            assertEquals(request.getClass(), request.toMetric().getClass());
            var metricJson = JsonUtils.valueToTree(request.toMetric());
            var metricCursor = (wrapped ? metricJson.path("search") : metricJson).path("lastHit");
            assertEquals(JsonUtils.valueToTree(Map.of("id", "last-id")), metricCursor);
            var correlation = Metadata.of("requestId", request.getRequestId()).with("sessionId", "search-session");
            TestFixture.create().whenApplying(ignored -> {
                SearchDocumentsResult result = async
                        ? client.<SearchDocumentsResult>send(request).get(5, TimeUnit.SECONDS)
                        : client.sendAndWait(request);
                assertArrayEquals(document.getDocument().getValue(), result.getMatches().getFirst().getDocument().getValue());
                return result.size();
            }).expectResult(1).expectMetrics(
                    new Message(request.toMetric(), correlation),
                    new Message(response.toMetric(), correlation.with("request", request.toMetric())
                            .with("requestType", request.getClass().getSimpleName())
                            .with("resultType", "SearchDocumentsResult")));
        } finally {
            application.shutDown();
        }
    }
}
