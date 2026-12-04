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

package io.fluxzero.sdk.persisting.search.client;

import io.fluxzero.common.api.Request;
import io.fluxzero.common.api.search.*;
import io.fluxzero.common.websocket.WebSocketCapabilities;
import io.fluxzero.sdk.common.websocket.WebsocketSession;
import io.fluxzero.sdk.configuration.client.WebSocketClient;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class WebSocketSearchReferenceCapabilityTest {
    @Test
    void selectedPeerIsCheckedAgainAfterCapabilityLoss() {
        var session = mock(WebsocketSession.class);
        var search = SearchDocuments.builder().query(SearchQuery.builder().collection("items").build()).build();
        List<Request> requests = List.of(search,
                new SearchModelDocuments(search, List.of(ModelRelationConstraint.builder()
                        .direction(ModelRelationConstraint.RelationDirection.ANCESTOR)
                        .query(SearchQuery.builder().collection("parents").build()).build())),
                new SearchModelGraphDocuments(search, List.of(), ModelGraphComposition.builder().build()),
                new CollectionSearchRequest(search));
        try (var client = new WebSocketSearchClient(URI.create("ws://localhost/search"), WebSocketClient.newInstance(
                WebSocketClient.ClientConfig.builder().runtimeBaseUrl("ws://localhost").name("reference-test").build()), false)) {
            for (var request : requests) {
                when(session.getHandshakeResponseHeaders()).thenReturn(Map.of(
                        WebSocketCapabilities.SEARCH_REFERENCE_VERSION_HEADER.toLowerCase(), List.of("1")));
                assertSame(request, client.adaptRequestForSession(request, session));
                for (var headers : List.of(Map.<String, List<String>>of(),
                        Map.of(WebSocketCapabilities.SEARCH_REFERENCE_VERSION_HEADER, List.of("2")))) {
                    when(session.getHandshakeResponseHeaders()).thenReturn(headers);
                    var failure = assertThrows(UnsupportedOperationException.class,
                            () -> client.adaptRequestForSession(request, session));
                    assertTrue(failure.getMessage().contains("upgrade Runtime"));
                }
            }
        }
    }
}
