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

import io.fluxzero.common.api.Data;
import io.fluxzero.common.api.Request;
import io.fluxzero.common.api.RequestResult;
import io.fluxzero.common.api.search.SearchDocuments;
import io.fluxzero.common.api.search.SearchDocumentsResult;
import io.fluxzero.common.api.search.SearchQuery;
import io.fluxzero.common.api.search.SerializedDocument;
import io.fluxzero.sdk.configuration.client.WebSocketClient;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.*;

class WebSocketSearchReferenceTest {
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void bothPaginationPathsKeepResultsAndSendOnlyAReference(boolean asynchronous) {
        try (StubClient client = new StubClient()) {
            var search = SearchDocuments.builder().query(SearchQuery.builder().collection("items").build()).maxSize(3).build();
            var hits = asynchronous ? client.searchAsync(search, 2).join() : client.search(search, 2).toList();
            assertEquals(List.of("1", "2", "3"), hits.stream().map(h -> h.getId()).toList());
            assertEquals(2, client.requests.size());
            assertNull(client.requests.getFirst().getLastHit());
            var cursor = client.requests.getLast().getLastHit();
            assertEquals("2", cursor.getId());
            assertTrue(cursor.deserializeDocument().getEntries().isEmpty());
            assertTrue(cursor.getDocument().getValue().length < 100);
            assertEquals(65536, client.results.getFirst().getMatches().getFirst().getDocument().getValue().length);
        }
    }

    private static final class StubClient extends WebSocketSearchClient {
        private final List<SearchDocuments> requests = new ArrayList<>();
        private final List<SearchDocumentsResult> results = List.of(
                new SearchDocumentsResult(1, List.of(document("1"), document("2"))),
                new SearchDocumentsResult(2, List.of(document("3"))));

        StubClient() {
            super(URI.create("ws://localhost/search"), WebSocketClient.newInstance(
                    WebSocketClient.ClientConfig.builder().runtimeBaseUrl("ws://localhost").name("reference-test").build()), false);
        }

        @Override
        @SuppressWarnings("unchecked")
        protected <R extends RequestResult> CompletableFuture<R> send(Request request) {
            var result = results.get(requests.size());
            requests.add((SearchDocuments) request);
            return CompletableFuture.completedFuture((R) result);
        }

        private static SerializedDocument document(String id) {
            return new SerializedDocument(id, Long.valueOf(id), null, "items",
                    new Data<>(new byte[65536], "Example", 0), "summary", Set.of(), Set.of());
        }
    }
}
