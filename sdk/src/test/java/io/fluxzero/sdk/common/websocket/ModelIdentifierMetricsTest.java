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

package io.fluxzero.sdk.common.websocket;

import io.fluxzero.common.api.Metadata;
import io.fluxzero.common.api.Request;
import io.fluxzero.common.api.modeling.ModelDeletionCascade;
import io.fluxzero.common.api.modeling.ModelDeletionPlan;
import io.fluxzero.common.api.modeling.PlanModelDeletion;
import io.fluxzero.common.application.SimplePropertySource;
import io.fluxzero.common.serialization.compression.CompressionAlgorithm;
import io.fluxzero.common.websocket.WebSocketTransportCodecs;
import io.fluxzero.common.websocket.WebSocketTransportFormat;
import io.fluxzero.sdk.common.Message;
import io.fluxzero.sdk.configuration.client.WebSocketClient;
import io.fluxzero.sdk.test.TestFixture;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.net.URI;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ModelIdentifierMetricsTest {

    @Test
    void modelIdentifiersAreNamedUnlessDisabled() {
        assertTrue(AbstractWebsocketClient.modelIdentifierMetricsEnabled(new SimplePropertySource(Map.of())));
        assertTrue(AbstractWebsocketClient.modelIdentifierMetricsEnabled(new SimplePropertySource(Map.of(
                AbstractWebsocketClient.MODEL_IDENTIFIER_METRICS_ENABLED_PROPERTY, "true"))));
        assertFalse(AbstractWebsocketClient.modelIdentifierMetricsEnabled(new SimplePropertySource(Map.of(
                AbstractWebsocketClient.MODEL_IDENTIFIER_METRICS_ENABLED_PROPERTY, " false "))));
    }

    @ParameterizedTest
    @CsvSource({"true,", "true,true", "false,false"})
    void requestAndResultMetricsFollowTheProperty(boolean named, String configured) throws Exception {
        Request request = new PlanModelDeletion("order-1", ModelDeletionCascade.DESCENDANTS);
        var response = new ModelDeletionPlan(
                request.getRequestId(), "order-1", ModelDeletionCascade.DESCENDANTS, 4, 16, 9L, "fingerprint",
                2, 0, 3L, 1L, List.of("order-1", "line-1"));
        var session = mock(WebsocketSession.class);
        when(session.isOpen()).thenReturn(true);
        when(session.getUserProperties()).thenReturn(new HashMap<>(Map.of(
                AbstractWebsocketClient.SELECTED_COMPRESSION_ALGORITHM_USER_PROPERTY, CompressionAlgorithm.NONE,
                AbstractWebsocketClient.SELECTED_TRANSPORT_FORMAT_USER_PROPERTY, WebSocketTransportFormat.JSON)));
        when(session.getRequestURI()).thenReturn(URI.create("ws://localhost"));
        var application = WebSocketClient.newInstance(WebSocketClient.ClientConfig.builder()
                .runtimeBaseUrl("ws://localhost").name("model-identifier-metrics").build());
        var properties = new SimplePropertySource(configured == null ? Map.of() : Map.of(
                AbstractWebsocketClient.MODEL_IDENTIFIER_METRICS_ENABLED_PROPERTY, configured));
        try (var client = new AbstractWebsocketClient(mock(WebsocketConnector.class), URI.create("ws://localhost"),
                application, true, Duration.ofSeconds(2), AbstractWebsocketClient.defaultObjectMapper, 1,
                properties, AbstractWebsocketClient::createPingScheduler) {
            @Override
            protected WebsocketSession connectToServer(WebsocketConnector connector, URI uri,
                                                         WebsocketSession previous) {
                return session;
            }

            @Override
            protected String getNegotiatedSessionId(WebsocketSession ignored) {
                return "model-session";
            }
        }) {
            var codec = WebSocketTransportCodecs.json(AbstractWebsocketClient.defaultObjectMapper);
            when(session.sendBinaryAsync(any(), anyInt())).thenAnswer(call -> {
                ByteBuffer buffer = call.getArgument(0);
                byte[] bytes = new byte[buffer.remaining()];
                buffer.get(bytes);
                assertEquals("order-1", ((PlanModelDeletion) codec.decode(bytes)).getModelId(),
                             "The property must not change the request itself");
                client.onMessage(codec.encode(response), session);
                return CompletableFuture.completedFuture(null);
            });
            Object requestMetric = named ? request.toMetric()
                    : ((PlanModelDeletion) request).toMetric().withoutModelIdentifiers();
            Object resultMetric = named ? response.toMetric() : response.toMetric().withoutModelIdentifiers();
            var correlation = Metadata.of("requestId", request.getRequestId()).with("sessionId", "model-session");
            TestFixture.create().whenApplying(ignored -> {
                ModelDeletionPlan result = client.sendAndWait(request);
                return result.getSampleModelIds();
            }).expectResult(List.of("order-1", "line-1")).expectMetrics(
                    new Message(requestMetric, correlation),
                    new Message(resultMetric, correlation.with("request", requestMetric)
                            .with("requestType", "PlanModelDeletion")
                            .with("resultType", "ModelDeletionPlan")));
        } finally {
            application.shutDown();
        }
    }
}
