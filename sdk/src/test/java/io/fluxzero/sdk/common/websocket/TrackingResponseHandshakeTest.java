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

package io.fluxzero.sdk.common.websocket;

import io.fluxzero.common.api.ResultBatch;
import io.fluxzero.common.api.VoidResult;
import io.fluxzero.common.api.tracking.MessageBatch;
import io.fluxzero.common.api.tracking.MixedTrackingResultCodec;
import io.fluxzero.common.api.tracking.ReadResult;
import io.fluxzero.common.websocket.WebSocketCapabilities;
import io.fluxzero.sdk.configuration.client.WebSocketClient;
import io.fluxzero.sdk.tracking.client.WebsocketTrackingClient;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

import static io.fluxzero.common.MessageType.EVENT;
import static io.fluxzero.common.websocket.WebSocketTransportFormat.BINARY;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class TrackingResponseHandshakeTest {
    @Test
    void onlyStandardTrackingClientsOptInAutomatically() throws Exception {
        var uri = URI.create("ws://localhost");
        var owner = WebSocketClient.newInstance(WebSocketClient.ClientConfig.builder().name("test")
                                                        .runtimeBaseUrl(uri.toString()).disableMetrics(true).build());
        try (AbstractWebsocketClient standard = new WebsocketTrackingClient(uri, owner, EVENT, null, false);
             AbstractWebsocketClient custom = new WebsocketTrackingClient(uri, owner, EVENT, null, false) {}) {
            var supported = new AtomicBoolean();
            WebsocketConnector connector = (endpoint, options, url) -> {
                supported.set(WebSocketCapabilities.supportsMixedTrackingResults(options.headers()));
                return mock(WebsocketSession.class);
            };
            var session = standard.connectToServer(connector, uri);
            assertTrue(supported.get());
            when(session.getUserProperties()).thenReturn(new ConcurrentHashMap<>(Map.of(
                    AbstractWebsocketClient.SELECTED_TRANSPORT_FORMAT_USER_PROPERTY, BINARY)));
            var page = new MessageBatch(new int[]{0, 128}, List.of(), 3L, null, true);
            var results = new ResultBatch(List.of(new ReadResult(1, page), new VoidResult(2)));
            var bytes = MixedTrackingResultCodec.ENCODER.tryEncode(results, BINARY);
            var decoded = assertInstanceOf(ResultBatch.class, standard.transportCodec(session).decode(bytes));
            assertEquals(2L, assertInstanceOf(VoidResult.class, decoded.getResults().getLast()).getRequestId());
            custom.connectToServer(connector, uri);
            assertFalse(supported.get());
        } finally {
            owner.shutDown();
        }
    }
}
