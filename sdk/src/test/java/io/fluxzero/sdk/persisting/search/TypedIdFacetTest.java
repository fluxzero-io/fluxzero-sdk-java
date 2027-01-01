/*
 * Copyright (c) Fluxzero IP B.V. or its affiliates. All Rights Reserved.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package io.fluxzero.sdk.persisting.search;

import io.fluxzero.common.api.HasId;
import io.fluxzero.common.api.search.Constraint;
import io.fluxzero.common.application.SimplePropertySource;
import io.fluxzero.common.search.Facet;
import io.fluxzero.common.serialization.JsonUtils;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.common.Message;
import io.fluxzero.sdk.common.serialization.jackson.JacksonSerializer;
import io.fluxzero.sdk.configuration.ApplicationProperties;
import io.fluxzero.sdk.configuration.DefaultFluxzero;
import io.fluxzero.sdk.configuration.client.Client;
import io.fluxzero.sdk.configuration.client.LocalClient;
import io.fluxzero.sdk.modeling.EntityId;
import io.fluxzero.sdk.modeling.Id;
import io.fluxzero.sdk.modeling.Model;
import io.fluxzero.sdk.persisting.eventsourcing.Apply;
import io.fluxzero.sdk.test.TestFixture;
import io.fluxzero.sdk.tracking.handling.Association;
import io.fluxzero.sdk.tracking.handling.HandleEvent;
import io.fluxzero.sdk.tracking.handling.HandleQuery;
import io.fluxzero.sdk.tracking.handling.Request;
import io.fluxzero.sdk.tracking.handling.Stateful;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static io.fluxzero.common.api.search.constraints.AllConstraint.all;
import static io.fluxzero.common.api.search.constraints.AnyConstraint.any;
import static io.fluxzero.common.api.search.constraints.FacetConstraint.matchFacet;
import static io.fluxzero.common.api.search.constraints.NotConstraint.not;
import static io.fluxzero.sdk.configuration.ApplicationProperties.DEFAULTS_VERSION_PROPERTY;
import static io.fluxzero.sdk.configuration.ApplicationProperties.FUNCTIONAL_ID_FACETS_PROPERTY;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class TypedIdFacetTest {

    private static final OwnerId OWNER = new OwnerId("owner");
    private static final MailId MAIL = new MailId("Al@x.nl");
    private static final Asset ASSET = new Asset(
            new AssetId("1"), OWNER, MAIL, Kind.BIG, "owner", List.of(new OwnerId("first"), new OwnerId("second")),
            Map.of("main", new OwnerId("mapped")), new Nested(new OwnerId("nested")));

    @ParameterizedTest
    @CsvSource({",,false", "2026.12.31,,false", "2027.01.01,,true", "2027.06.01,,true",
                ",true,true", "2026.12.31,true,true", "2027.01.01,false,false", "2027.06.01, false ,false"})
    void versionAndPropertyPrecedence(String version, String override, boolean expected) {
        Map<String, String> properties = new HashMap<>();
        if (version != null) {
            properties.put(DEFAULTS_VERSION_PROPERTY, version);
        }
        if (override != null) {
            properties.put(FUNCTIONAL_ID_FACETS_PROPERTY, override);
        }
        assertEquals(expected, ApplicationProperties.functionalIdFacets(new SimplePropertySource(properties)));
    }

    @Test
    void invalidDefaultsVersionFails() {
        assertThrows(IllegalArgumentException.class, () -> ApplicationProperties.functionalIdFacets(
                new SimplePropertySource(Map.of(DEFAULTS_VERSION_PROPERTY, "invalid"))));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void typedIdsFindTheirFacets(boolean async) {
        fixture(async, "2027.01.01").givenCommands(new CreateAsset(ASSET))
                .whenApplying(fc -> facets(fc, Asset.class))
                .expectResult(Set.of("ownerId=owner", "mail=al@x.nl", "kind=BIG", "text=owner", "owners=first",
                                     "owners=second", "byRole/main=mapped", "nested/ownerId=nested"))
                .andThen()
                .whenApplying(fc -> List.of(
                        count(matchFacet("ownerId", OWNER)), count(matchFacet("ownerId", List.of(OWNER))),
                        count(matchFacet("ownerId", "owner")), count(matchFacet("text", OWNER)),
                        count(matchFacet("mail", MAIL)), count(matchFacet("mail", new MailId("AL@x.nl"))),
                        count(matchFacet("kind", Kind.BIG)), count(matchFacet("kind", "BIG")),
                        count(matchFacet("owners", List.of(new OwnerId("other"), new OwnerId("second")))),
                        count(matchFacet("byRole/main", new OwnerId("mapped"))),
                        count(matchFacet("nested/ownerId", new OwnerId("nested")))))
                .expectResult(List.of(1L, 1L, 1L, 1L, 1L, 1L, 1L, 1L, 1L, 1L, 1L))
                .andThen()
                .whenApplying(fc -> List.of(
                        count(matchFacet("ownerId", new OwnerId("other"))),
                        count(matchFacet("ownerId", new OwnerId("OWNER"))),
                        count(matchFacet("kind", List.of(Kind.SMALL))),
                        count(not(matchFacet("ownerId", OWNER)))))
                .expectResult(List.of(0L, 0L, 0L, 0L));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void withoutDefaultsVersionNothingChanges(boolean async) {
        fixture(async, null).givenCommands(new CreateAsset(ASSET))
                .whenApplying(fc -> facets(fc, Asset.class))
                .expectResult(Set.of("ownerId=own-owner", "mail=al@x.nl", "kind=BIG", "text=owner",
                                     "owners=own-first", "owners=own-second", "byRole/main=own-mapped",
                                     "nested/ownerId=own-nested"))
                .andThen()
                .whenApplying(fc -> List.of(
                        count(matchFacet("ownerId", OWNER)), count(matchFacet("ownerId", List.of(OWNER))),
                        count(matchFacet("text", OWNER)), count(matchFacet("text", List.of(OWNER))),
                        count(matchFacet("mail", MAIL)), count(matchFacet("kind", Kind.BIG))))
                .expectResult(List.of(0L, 1L, 1L, 0L, 0L, 0L));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void statefulHandlersStoreFunctionalIds(boolean async) {
        fixture(async, "2027.01.01").registerHandlers(Watcher.class)
                .givenEvents(new Watched("1", OWNER))
                .whenApplying(fc -> facets(fc, Watcher.class))
                .expectResult(Set.of("ownerId=owner"))
                .andThen()
                .whenApplying(fc -> Fluxzero.search(Watcher.class).matchFacet("ownerId", OWNER).count())
                .expectResult(1L);
    }

    @Test
    void documentsStoredBeforeTheSwitchAreStillFound() {
        Client client = LocalClient.newInstance();
        try (var legacy = application(client, new JacksonSerializer(), Map.of());
             var modern = application(client, new JacksonSerializer(),
                                      Map.of(DEFAULTS_VERSION_PROPERTY, "2027.01.01"))) {
            legacy.documentStore().index(ASSET, "old", "assets").join();
            modern.documentStore().index(ASSET, "new", "assets").join();

            assertEquals(Set.of("old", "new"), ids(modern, matchFacet("ownerId", OWNER)));
            assertEquals(Set.of("old", "new"), ids(modern, matchFacet("ownerId", List.of(OWNER))));
            assertEquals(Set.of("old", "new"), ids(modern, matchFacet("mail", MAIL)));
            assertEquals(Set.of(), ids(modern, not(matchFacet("ownerId", OWNER))));
            assertEquals(Set.of("old", "new"), ids(modern, any(
                    matchFacet("ownerId", new TeamId("owner")), matchFacet("ownerId", OWNER))));
            assertEquals(Set.of("old", "new"), ids(modern, all(
                    matchFacet("kind", Kind.BIG), any(matchFacet("ownerId", OWNER), matchFacet("text", "none")))));

            modern.documentStore().index(ASSET, "old", "assets").join();
            assertEquals(Set.of("old", "new"), ids(modern, matchFacet("ownerId", "owner")));
            assertEquals(Set.of("old", "new"), ids(legacy, matchFacet("ownerId", OWNER)));
        }
    }

    @Test
    void reindexedModelStoresFunctionalIds() {
        Client client = LocalClient.newInstance();
        try (var legacy = application(client, new JacksonSerializer(), Map.of());
             var modern = application(client, new JacksonSerializer(),
                                      Map.of(FUNCTIONAL_ID_FACETS_PROPERTY, "true"))) {
            legacy.executeModelCommit(new Message(new CreateAsset(ASSET))).join();
            assertEquals(1, modern.documentStore().search(Asset.class).matchFacet("ownerId", OWNER).count());
            assertEquals(0, modern.documentStore().search(Asset.class).matchFacet("ownerId", "owner").count());

            modern.execute(fc -> Fluxzero.loadGraph(ASSET.assetId()).reindex());
            assertEquals(1, modern.documentStore().search(Asset.class).matchFacet("ownerId", "owner").count());
        }
    }

    @Test
    void applicationsThatShareASerializerKeepTheirOwnChoice() {
        var serializer = new JacksonSerializer();
        try (var modern = application(LocalClient.newInstance(), serializer,
                                      Map.of(FUNCTIONAL_ID_FACETS_PROPERTY, "true"));
             var legacy = application(LocalClient.newInstance(), serializer, Map.of())) {
            for (var app : List.of(modern, legacy)) {
                // Deliberately execute under the other application's context.
                (app == modern ? legacy : modern).execute(ignored -> {
                    var store = app.documentStore().forNamespace("other");
                    store.index(ASSET, "3", "assets").join();
                    store.index(List.of(ASSET), "assets").join();
                    store.prepareIndex(ASSET).id("2").collection("assets").index().join();
                    assertEquals(Set.of(app == modern ? "owner" : "own-owner"),
                                 store.search("assets").facetStats().stream()
                                         .filter(stats -> stats.getName().equals("ownerId"))
                                         .map(stats -> stats.getValue()).collect(Collectors.toSet()));
                    assertEquals(app == modern ? 3 : 0,
                                 store.search("assets").matchFacet("ownerId", OWNER).count());
                });
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"2026.12.31", "2027.01.01"})
    void constraintFromAMessageKeepsFiltering(String defaultsVersion) {
        fixture(true, defaultsVersion).registerHandlers(new AssetCounter())
                .givenCommands(new CreateAsset(ASSET))
                .whenApplying(fc -> List.of(
                        Fluxzero.queryAndWait(new CountAssets(matchFacet("text", "owner"))),
                        Fluxzero.queryAndWait(new CountAssets(matchFacet("text", "other"))),
                        Fluxzero.queryAndWait(new CountAssets(not(matchFacet("text", "other")))),
                        Fluxzero.queryAndWait(new CountAssets(matchFacet("ownerId", List.of(OWNER)))),
                        Fluxzero.queryAndWait(new CountAssets(matchFacet("ownerId", new OwnerId("other"))))))
                .expectResult(List.of(1L, 0L, 1L, 1L, 0L));
    }

    @Test
    void storeUsesItsOwnChoiceWhileAnotherStoreCreatesDocuments() {
        try (var modern = application(LocalClient.newInstance(), new JacksonSerializer(),
                                      Map.of(FUNCTIONAL_ID_FACETS_PROPERTY, "true"));
             var legacy = application(LocalClient.newInstance(), new JacksonSerializer(), Map.of())) {
            // A local search store can run handlers of another application while it rewrites a document.
            DefaultDocumentStore.createDocuments(modern.documentStore(), () -> legacy.documentStore()
                    .index(ASSET, "1", "assets")).join();
            assertEquals(Set.of("1"), ids(legacy, matchFacet("ownerId", "own-owner")));
        }
    }

    @Test
    void constraintInAMessageKeepsItsId() {
        for (Object value : List.of(OWNER, List.of(OWNER))) {
            Constraint constraint = matchFacet("ownerId", value);
            assertEquals(JsonUtils.asJson(constraint),
                         JsonUtils.asJson(JsonUtils.convertValue(constraint, Constraint.class)));
            assertEquals(matchFacet("ownerId", value instanceof OwnerId ? "owner" : "own-owner"), constraint);
        }
        assertEquals("{\"facet\":{\"name\":\"ownerId\",\"value\":\"owner\"}}",
                     JsonUtils.asJson(matchFacet("ownerId", "owner")));
        assertEquals("{\"facet\":{\"name\":\"assetId\",\"value\":\"1\"}}",
                     JsonUtils.asJson(matchFacet("assetId", new AssetId("1"))));
    }

    private static TestFixture fixture(boolean async, String defaultsVersion) {
        var builder = DefaultFluxzero.builder().replacePropertySource(ignored -> new SimplePropertySource(
                defaultsVersion == null ? Map.of() : Map.of(DEFAULTS_VERSION_PROPERTY, defaultsVersion)));
        return async ? TestFixture.createAsync(builder) : TestFixture.create(builder);
    }

    private static Fluxzero application(Client client, JacksonSerializer serializer, Map<String, String> properties) {
        return DefaultFluxzero.builder().disableKeepalive().disableShutdownHook().replaceSerializer(serializer)
                .replacePropertySource(ignored -> new SimplePropertySource(properties)).build(client);
    }

    private static Set<String> facets(Fluxzero fluxzero, Class<?> type) {
        return fluxzero.documentStore().search(type).facetStats().stream()
                .map(stats -> stats.getName() + "=" + stats.getValue()).collect(Collectors.toSet());
    }

    private static long count(Constraint constraint) {
        return Fluxzero.search(Asset.class).constraint(constraint).count();
    }

    private static Set<String> ids(Fluxzero fluxzero, Constraint constraint) {
        return fluxzero.documentStore().search("assets").constraint(constraint).streamHits()
                .map(hit -> hit.getId()).collect(Collectors.toSet());
    }

    static class AssetId extends Id<Asset> {
        public AssetId(String id) {
            super(id);
        }
    }

    static class OwnerId extends Id<Object> {
        public OwnerId(String id) {
            super(id, "own-");
        }
    }

    static class TeamId extends Id<Object> {
        public TeamId(String id) {
            super(id, "team-");
        }
    }

    static class MailId extends Id<Object> {
        public MailId(String id) {
            super(id, false);
        }
    }

    enum Kind implements HasId {
        BIG, SMALL;

        @Override
        public String getId() {
            return this == BIG ? "b" : "BIG";
        }
    }

    record Nested(@Facet OwnerId ownerId) {
    }

    @Model(searchable = true)
    record Asset(@EntityId AssetId assetId, @Facet OwnerId ownerId, @Facet MailId mail, @Facet Kind kind,
                 @Facet String text, @Facet Collection<OwnerId> owners, @Facet Map<String, OwnerId> byRole,
                 @Facet Nested nested) {
    }

    record CreateAsset(AssetId assetId, Asset asset) {
        CreateAsset(Asset asset) {
            this(asset.assetId(), asset);
        }

        @Apply
        Asset apply() {
            return asset;
        }
    }

    record CountAssets(Constraint filter) implements Request<Long> {
    }

    static class AssetCounter {
        @HandleQuery
        long handle(CountAssets query) {
            return count(query.filter());
        }
    }

    record Watched(String watchId, OwnerId ownerId) {
    }

    @Stateful
    record Watcher(@EntityId @Association String watchId, @Facet OwnerId ownerId) {
        @HandleEvent
        static Watcher on(Watched event) {
            return new Watcher(event.watchId(), event.ownerId());
        }
    }
}
