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
package io.fluxzero.sdk.test.contracts;

import io.fluxzero.common.api.HasId;
import io.fluxzero.common.api.search.Constraint;
import io.fluxzero.common.api.search.SearchDocuments;
import io.fluxzero.common.api.search.SearchQuery;
import io.fluxzero.common.api.search.SerializedDocument;
import io.fluxzero.common.search.SearchExclude;
import io.fluxzero.sdk.configuration.DefaultFluxzero;
import io.fluxzero.sdk.configuration.client.Client;
import io.fluxzero.sdk.modeling.Id;
import io.fluxzero.sdk.persisting.search.SearchHit;
import io.fluxzero.sdk.persisting.search.client.SearchClient;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.BiConsumer;
import java.util.stream.IntStream;

import static io.fluxzero.common.api.search.constraints.AllConstraint.all;
import static io.fluxzero.common.api.search.constraints.AnyConstraint.any;
import static io.fluxzero.common.api.search.constraints.NotConstraint.not;
import static io.fluxzero.common.api.search.constraints.ContainsConstraint.contains;
import static io.fluxzero.common.api.search.constraints.ExistsConstraint.exists;
import static io.fluxzero.common.api.search.constraints.LookAheadConstraint.lookAhead;
import static io.fluxzero.common.api.search.constraints.MatchConstraint.match;
import static io.fluxzero.common.api.search.constraints.QueryConstraint.query;
import static java.util.stream.Collectors.toSet;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Ordinary document search contract, intentionally independent of Model/Graph APIs. */
@Timeout(30)
public abstract class DocumentSearchContract {
    protected abstract Client client(String namespace);

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void collectionValueProfileHasAnnotationIndependentResults(boolean async) {
        try (var app = DefaultFluxzero.builder().disableKeepalive().disableShutdownHook()
                .replacePropertySource(ignored -> new io.fluxzero.common.application.SimplePropertySource(
                        java.util.Map.of("fluxzero.defaults.version", "2026.10.09")))
                .build(client("value-contract-" + UUID.randomUUID()))) {
            app.apply(fc -> {
                for (boolean indexed : List.of(false, true)) {
                    String collection = "prices-" + indexed;
                    for (var entry : java.util.Map.of("sparse", List.of(10, 100), "middle", List.of(40, 60),
                            "empty", List.<Integer>of()).entrySet()) {
                        Object value = indexed ? new IndexedPrices(entry.getValue()) : new PlainPrices(entry.getValue());
                        fc.documentStore().index(value, entry.getKey(), collection).join();
                    }
                    var range = fc.documentStore().search(collection).between(30, 70, "prices");
                    assertEquals(2, async ? range.fetchAsync(10).join().size() : range.fetchAll().size());
                    var sort = fc.documentStore().search(collection).sortBy("prices");
                    assertEquals(List.of("sparse", "middle", "empty"), sort.streamHits(1).map(SearchHit::getId).toList());
                    assertEquals(List.of("sparse", "middle", "empty"), fc.documentStore().search(collection)
                            .sortBy("prices", true).streamHits(1).map(SearchHit::getId).toList());
                    assertEquals(List.of("sparse", "middle", "empty"), fc.documentStore().search(collection)
                            .sortBy("prices").exclude("prices").streamHits(1).map(SearchHit::getId).toList());
                    assertEquals(1, fc.documentStore().search(collection)
                            .constraint(io.fluxzero.common.api.search.SearchValue.max("prices").below(70)).count());
                    assertEquals(1, fc.documentStore().search(collection)
                            .constraint(not(io.fluxzero.common.api.search.constraints.BetweenConstraint.between(30, 70, "prices"))).count());
                    String target = "moved-" + indexed;
                    fc.documentStore().search(collection).between(30, 70, "prices").move(target).join();
                    assertEquals(0, fc.documentStore().search(collection).between(30, 70, "prices").count());
                    assertEquals(2, fc.documentStore().search(target).between(30, 70, "prices").count());
                    fc.documentStore().search(target).between(30, 70, "prices").delete().join();
                    assertEquals(0, fc.documentStore().search(target).count());
                }
                return null;
            });
        }
    }

    @org.junit.jupiter.api.Test
    void collectionValuePagesDisambiguateIdenticalIdsAcrossCollections() {
        try (var app = DefaultFluxzero.builder().disableKeepalive().disableShutdownHook()
                .replacePropertySource(ignored -> new io.fluxzero.common.application.SimplePropertySource(
                        java.util.Map.of("fluxzero.search.collectionValues", "true")))
                .build(client("value-ties-" + UUID.randomUUID()))) {
            var store = app.documentStore();
            for (String collection : List.of("one", "two")) {
                store.index(new IndexedPrices(List.of(10)), "same", collection).join();
            }
            assertEquals(2, store.search(SearchQuery.builder().collections(List.of("one", "two"))).sortBy("prices").exclude("prices").streamHits(1).count());
            assertEquals(2, store.search(SearchQuery.builder().collections(List.of("one", "two"))).streamHits(1).count());
        }
    }

    @org.junit.jupiter.api.Test
    void typedIdFacetsMatchDocumentsStoredBeforeAndAfterTheSwitch() {
        var client = client("typed-facets-" + UUID.randomUUID());
        try (var legacy = DefaultFluxzero.builder().disableKeepalive().disableShutdownHook().build(client);
             var modern = DefaultFluxzero.builder().disableKeepalive().disableShutdownHook()
                     .replacePropertySource(ignored -> new io.fluxzero.common.application.SimplePropertySource(
                             java.util.Map.of("fluxzero.search.functionalIdFacets", "true"))).build(client)) {
            PrefixedOwnerId owner = new PrefixedOwnerId("owner");
            legacy.documentStore().index(new Owned(owner), "old", "owned").join();
            modern.documentStore().index(new Owned(owner), "new", "owned").join();
            modern.documentStore().index(new Owned(new PrefixedOwnerId("other")), "other", "owned").join();

            var search = modern.documentStore().search("owned");
            assertEquals(Set.of("old", "new"), search.matchFacet("ownerId", owner).streamHits()
                    .map(SearchHit::getId).collect(toSet()));
            assertEquals(1, modern.documentStore().search("owned")
                    .not(io.fluxzero.common.api.search.constraints.FacetConstraint.matchFacet("ownerId", List.of(owner))).count());
            assertEquals(Set.of("own-owner", "owner", "other"), modern.documentStore().search("owned").facetStats()
                    .stream().map(io.fluxzero.common.api.search.FacetStats::getValue).collect(toSet()));
            modern.documentStore().search("owned").matchFacet("ownerId", owner).delete().join();
            assertEquals(1, modern.documentStore().search("owned").count());
        }
    }

    record Owned(@io.fluxzero.common.search.Facet PrefixedOwnerId ownerId) { }

    static class PrefixedOwnerId extends io.fluxzero.sdk.modeling.Id<Object> {
        PrefixedOwnerId(String id) { super(id, "own-"); }
    }

    @org.junit.jupiter.api.Test
    void explicitSortsEncodeLiteralSelectorPrefixesRegardlessOfCallOrder() {
        try (var app = DefaultFluxzero.builder().disableKeepalive().disableShutdownHook()
                .build(client("literal-sort-" + UUID.randomUUID()))) {
            var store = app.documentStore();
            store.index(new LiteralSort(1, List.of(10)), "first", "values").join();
            store.index(new LiteralSort(2, List.of(10)), "second", "values").join();
            assertEquals(List.of("first", "second"), store.search("values").sortBy("$values:foo")
                    .sortBy(io.fluxzero.common.api.search.SearchValue.min("prices"))
                    .streamHits(1).map(SearchHit::getId).toList());
            assertEquals(List.of("first", "second"), store.search("values")
                    .sortBy(io.fluxzero.common.api.search.SearchValue.min("prices")).sortBy("$values:foo")
                    .streamHits(1).map(SearchHit::getId).toList());
        }
    }

    public record LiteralSort(@com.fasterxml.jackson.annotation.JsonProperty("$values:foo")
                              @io.fluxzero.common.search.Sortable("$values:foo") int literal,
                              @io.fluxzero.common.search.Sortable List<Integer> prices) { }

    public record IndexedPrices(@io.fluxzero.common.search.Sortable List<Integer> prices) { }
    public record PlainPrices(List<Integer> prices) { }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void matchesTypedIdsExactlyByDefault(boolean async) {
        try (var app = DefaultFluxzero.builder().disableKeepalive().disableShutdownHook()
                .build(client("id-contract-" + UUID.randomUUID()))) {
            app.apply(fc -> {
                var store = fc.documentStore();
                for (String owner : List.of("owner", "Owner", "\u00f3wner", "other")) {
                    store.index(new OwnedDocument(new OwnerId(owner), new OwnerId(owner), new AnyCaseId(owner), owner,
                                                  Status.OPEN), owner, "owned").join();
                }
                var all = List.of("owner", "Owner", "\u00f3wner");
                BiConsumer<List<String>, Constraint> expect = (ids, constraint) -> {
                    var search = store.search("owned").constraint(constraint);
                    var found = async ? search.fetchAsync(10, OwnedDocument.class).join()
                            : search.fetchAll(OwnedDocument.class);
                    assertEquals(Set.copyOf(ids), found.stream().map(OwnedDocument::text).collect(toSet()),
                                 constraint::toString);
                };
                var id = new OwnerId("owner");
                expect.accept(List.of("owner"), match(id, "ownerId"));
                expect.accept(List.of("owner"), match(id, "anyId/id"));
                expect.accept(List.of("owner"), match(id, "text"));
                expect.accept(all, match(id, false, "ownerId"));
                expect.accept(all, match(id));
                expect.accept(all, match(List.of(id)));
                expect.accept(List.of("Owner", "\u00f3wner", "other"), not(match(id, "ownerId")));
                expect.accept(List.of("owner", "other"), any(match(id, "ownerId"), match("other", "text")));

                expect.accept(List.of("owner"), match(List.of(id), "ownerId"));
                expect.accept(List.of("Owner", "other"),
                              match(List.of(new OwnerId("Owner"), new OwnerId("other")), "ownerId"));
                expect.accept(all, match(List.of(id), false, "ownerId"));
                expect.accept(List.of("owner", "Owner", "\u00f3wner", "other"),
                              match(List.of("OWNER", new OwnerId("other")), "ownerId"));

                expect.accept(all, match(new AnyCaseId("OWNER"), "anyCaseId"));
                expect.accept(all, match(List.of(new AnyCaseId("OWNER")), "anyCaseId"));
                expect.accept(List.of("Owner"), match(new AnyCaseId("Owner"), true, "anyCaseId"));

                expect.accept(all, match("OWNER", "ownerId"));
                expect.accept(List.of("owner", "Owner", "\u00f3wner", "other"), match(Status.OPEN, "status"));
                expect.accept(List.of("owner", "Owner", "\u00f3wner", "other"),
                              match(List.of(NumberedStatus.OPEN), "status"));

                assertEquals(1, store.search("owned").match(id, "ownerId").count());
                assertEquals(3, store.search("owned").match(id, false, "ownerId").count());
                return null;
            });
        }
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void ignoresEmptyConstraints(boolean async) {
        try (var app = DefaultFluxzero.builder().disableKeepalive().disableShutdownHook()
                .build(client("empty-contract-" + UUID.randomUUID()))) {
            app.apply(fc -> {
                var store = fc.documentStore();
                store.index(new Assignment("bob", "alice"), "one", "assignments").join();
                store.index(new Assignment("alice", "bob"), "two", "assignments").join();
                BiConsumer<Integer, Constraint> expect = (count, constraint) -> {
                    var search = store.search("assignments").constraint(constraint);
                    assertEquals(count, (async ? search.fetchAsync(10, Assignment.class).join()
                            : search.fetchAll(Assignment.class)).size(), constraint::toString);
                };
                var bob = match("bob", "owner");
                expect.accept(1, any(bob, match(null)));
                expect.accept(1, any(bob, match(List.of(), "owner")));
                expect.accept(1, any(bob, not(match(null))));
                expect.accept(1, bob.or(match(null)));
                expect.accept(1, any(bob, all(match(null), not(match(null)))));
                expect.accept(1, not(any(bob, match(null))));
                expect.accept(1, all(bob, not(match(null))));
                expect.accept(2, not(match(null)));
                expect.accept(2, not(not(match(null))));
                expect.accept(2, any(match(null), match(null)));
                return null;
            });
        }
    }

    public record Assignment(String owner, String reviewer) { }

    public static class OwnerId extends Id<OwnedDocument> {
        public OwnerId(String id) {
            super(id, "owner-");
        }
    }

    public static class AnyCaseId extends Id<OwnedDocument> {
        public AnyCaseId(String id) {
            super(id, "any-", false);
        }
    }

    /** Serialized with a mixed-case value, unlike its lowercase search term. */
    public enum Status {
        @com.fasterxml.jackson.annotation.JsonProperty("Open") OPEN
    }

    public enum NumberedStatus implements HasId {
        OPEN;

        @Override
        public String getId() {
            return "1";
        }
    }

    public record OwnedDocument(OwnerId ownerId, Id<?> anyId, AnyCaseId anyCaseId, String text, Status status) { }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void keepsSearchExcludedContentOutOfFiltering(boolean async) {
        try (var app = DefaultFluxzero.builder().disableKeepalive().disableShutdownHook()
                .build(client("search-contract-" + UUID.randomUUID()))) {
            app.apply(fc -> {
                var store = fc.documentStore();
                var value = new SearchDocument("visiblevalue", "hiddenvalue");
                store.index(value, "one", "documents").join();
                for (var constraint : List.of(match("hiddenvalue"), match("hiddenvalue", "secret"),
                        lookAhead("hiddenvalue"), lookAhead("hiddenvalue", "secret"),
                        lookAhead("hi"), lookAhead("hi", "secret"),
                        contains("idden", true, true), contains("idden", true, true, "secret"),
                        query("hiddenvalue"), query("hiddenvalue", "secret"))) {
                    var search = store.search("documents").constraint(constraint);
                    var found = async ? search.fetchAsync(10, SearchDocument.class).join()
                            : search.fetchAll(SearchDocument.class);
                    assertTrue(found.isEmpty(), constraint::toString);
                }
                var search = store.search("documents").match("visiblevalue", "name");
                assertEquals(List.of(value), async ? search.fetchAsync(10, SearchDocument.class).join()
                        : search.fetchAll(SearchDocument.class));
                return null;
            });
        }
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void excludesPathsEvenWhenSearchableValuesOverlap(boolean async) {
        try (var app = DefaultFluxzero.builder().disableKeepalive().disableShutdownHook()
                .build(client("search-contract-" + UUID.randomUUID()))) {
            app.apply(fc -> {
                var store = fc.documentStore();
                var value = new SearchDocument("sharedvalue", "sharedvalue");
                store.index(value, "one", "documents").join();
                for (var constraint : List.of(match("sharedvalue", "secret"),
                        match("sharedvalue", true, "secret"), contains("sharedvalue", "secret"),
                        lookAhead("sh", "secret"), contains("ared", true, true, "secret"),
                        lookAhead("shared", "secret"), query("sharedvalue", "secret"),
                        any(match("sharedvalue", "secret"), match("absent", "name")))) {
                    var search = store.search("documents").constraint(constraint);
                    assertTrue((async ? search.fetchAsync(10).join() : search.fetchAll()).isEmpty(),
                               constraint::toString);
                }
                for (var constraint : List.of(match("sharedvalue"), match("sharedvalue", "name"),
                        exists("secret"), not(match("sharedvalue", "secret")))) {
                    var search = store.search("documents").constraint(constraint);
                    assertEquals(List.of(value), async ? search.fetchAsync(10, SearchDocument.class).join()
                            : search.fetchAll(SearchDocument.class));
                }
                return null;
            });
        }
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void pagesOrdinaryDocumentsWithAnInitialOffset(boolean async) {
        try (var app = DefaultFluxzero.builder().disableKeepalive().disableShutdownHook()
                .build(client("search-contract-" + UUID.randomUUID()))) {
            app.apply(fc -> {
                for (int i = 0; i < 9; i++) {
                    fc.documentStore().index(new SearchDocument("value-" + i, "hiddenvalue"),
                            "order-" + i, "documents", Instant.ofEpochSecond(i)).join();
                }
                var search = SearchDocuments.builder()
                        .query(SearchQuery.builder().collection("documents").build())
                        .sorting(List.of("timestamp")).skip(1).maxSize(5).build();
                var searchClient = fc.client().getSearchClient();
                assertEquals(IntStream.range(1, 6).mapToObj(i -> "order-" + i).toList(),
                        ids(searchClient, search, async));
                SerializedDocument cursor;
                try (var hits = searchClient.search(search.toBuilder().skip(0).maxSize(2).build(), 2)) {
                    cursor = hits.toList().getLast().getValue();
                }
                var resumed = search.toBuilder().lastHit(cursor).skip(2).maxSize(3).build();
                assertEquals(List.of("order-4", "order-5", "order-6"), ids(searchClient, resumed, async));
                return null;
            });
        }
    }

    private static List<String> ids(SearchClient client, SearchDocuments search, boolean async) {
        if (async) { return client.searchAsync(search, 2).join().stream().map(SearchHit::getId).toList(); }
        try (var hits = client.search(search, 2)) { return hits.map(SearchHit::getId).toList(); }
    }

    public record SearchDocument(String name, @SearchExclude String secret) {}
}
