/*
 * Copyright (c) Fluxzero IP B.V. or its affiliates. All Rights Reserved.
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
package io.fluxzero.sdk.persisting.search;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.fluxzero.common.Guarantee;
import io.fluxzero.common.api.Metadata;
import io.fluxzero.common.api.Data;
import io.fluxzero.common.api.SerializedMessage;
import io.fluxzero.common.api.search.ModelGraphComposition;
import io.fluxzero.common.api.search.SerializedDocument;
import io.fluxzero.common.handling.HandlerFilter;
import io.fluxzero.common.search.ModelGraphDocumentStitcher;
import io.fluxzero.common.search.ModelGraphDocumentManifest;
import io.fluxzero.common.serialization.Revision;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.common.serialization.DeserializationException;
import io.fluxzero.sdk.common.serialization.casting.Upcast;
import io.fluxzero.sdk.common.serialization.jackson.JacksonSerializer;
import io.fluxzero.sdk.modeling.EntityId;
import io.fluxzero.sdk.modeling.Graph;
import io.fluxzero.sdk.modeling.GraphProjection;
import io.fluxzero.sdk.modeling.Model;
import io.fluxzero.sdk.persisting.repository.ModelRepository;
import io.fluxzero.sdk.test.TestFixture;
import io.fluxzero.sdk.tracking.Consumer;
import io.fluxzero.sdk.tracking.handling.HandleDocument;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

class DocumentGraphUpcastingTest {
    private static final String COLLECTION = "upcast-graphs";
    private static final String ROOT_TYPE = "io.fluxzero.sdk.persisting.search.DocumentGraphUpcastingTest$Root";

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void graphRootIsUpcastExactlyOnce(boolean async) {
        var caster = new MoveName();
        fixture(async).registerCasters(caster).registerHandlers(new GraphReader())
                .whenExecuting(DocumentGraphUpcastingTest::indexLegacyGraph)
                .expectOnlyEvents("graph:Legacy name")
                .expectNoErrors();
        // The async fixture additionally decodes the indexed document for its own dispatch trace.
        assertEquals(async ? 2 : 1, caster.calls.get());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void rewrittenProjectionUsesTheFacetFormOfTheApplication(boolean functionalIds) {
        TestFixture.create(io.fluxzero.sdk.configuration.DefaultFluxzero.builder().replacePropertySource(ignored ->
                        new io.fluxzero.common.application.SimplePropertySource(Map.of(
                                "fluxzero.search.functionalIdFacets", String.valueOf(functionalIds)))))
                .registerCasters(new MoveName()).registerHandlers(new Object() {
                    @HandleDocument(graphMigration = io.fluxzero.sdk.tracking.handling.GraphMigrationTarget.PROJECTION)
                    Graph<Root> rewrite(Graph<Root> graph) { return graph; }
                }).whenExecuting(DocumentGraphUpcastingTest::indexLegacyGraph).expectNoErrors()
                .expectThat(fc -> assertTrue(fc.client().getSearchClient()
                        .fetch(new io.fluxzero.common.api.search.GetDocument("root", COLLECTION)).orElseThrow().getFacets()
                        .contains(new io.fluxzero.common.api.search.FacetEntry(
                                "owner", functionalIds ? "Legacy name" : "own-Legacy name"))));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void mixedMethodsRetainSingleMethodSelection(boolean async) {
        var caster = new MoveName();
        fixture(async).registerCasters(caster).registerHandlers(new MixedReader())
                .whenExecuting(DocumentGraphUpcastingTest::indexLegacyGraph)
                .expectOnlyEvents((Predicate<String>) value -> Set.of("ordinary:Legacy name", "graph:Legacy name")
                        .contains(value))
                .expectNoErrors();
        assertEquals(async ? 2 : 1, caster.calls.get());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void separateConsumersDoNotChangeOrdinaryDocuments(boolean async) {
        fixture(async).registerCasters(new MoveName()).registerHandlers(new GraphReader(), new OrdinaryReader())
                .whenExecuting(DocumentGraphUpcastingTest::indexLegacyGraph)
                .expectOnlyEvents("graph:Legacy name", "ordinary:Legacy name")
                .expectNoErrors();
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 2})
    void splitAndDropRemainOrdinarySemanticsButCannotSilentlyRemoveOrMultiplyGraphs(int outputs) {
        var serializer = new JacksonSerializer(List.of(new SplitRoot(outputs)));
        var reader = new DocumentMessageReader();
        reader.register(new OrdinaryReader(), HandlerFilter.ALWAYS_HANDLE);
        var document = legacyGraph(serializer);
        SerializedMessage source = new SerializedMessage(document.getDocument(), document.getMetadata(), "root", 0L);
        var messages = reader.read(List.of(source), COLLECTION, serializer).toList();
        assertEquals(outputs, messages.size());
        reader.register(new GraphReader(), HandlerFilter.ALWAYS_HANDLE);
        assertThrows(DeserializationException.class, () -> reader.read(List.of(source), COLLECTION, serializer).toList());
    }

    @Test
    void cancellationAndFilteredRegistrationRestoreOrdinaryStream() {
        var reader = new DocumentMessageReader();
        var first = reader.register(new GraphReader(), HandlerFilter.ALWAYS_HANDLE);
        var second = reader.register(new GraphReader(), HandlerFilter.ALWAYS_HANDLE);
        assertTrue(reader.readsGraphs(COLLECTION));
        first.cancel();
        first.cancel();
        assertTrue(reader.readsGraphs(COLLECTION));
        second.cancel();
        assertFalse(reader.readsGraphs(COLLECTION));
        reader.register(new MixedReader(), (type, method) -> method.getName().equals("ordinary"));
        assertFalse(reader.readsGraphs(COLLECTION));
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 2})
    void sourceHandlersRejectSplitOrDroppedStatesWithoutChangingOrdinaryReaders(int outputs) {
        var serializer = new JacksonSerializer(List.of(new SplitRoot(outputs)));
        var reader = new DocumentMessageReader();
        var document = legacyGraph(serializer);
        var source = new SerializedMessage(document.getDocument(), Metadata.empty(), "root", 0L);
        String topic = "$modelGraphComponents/UpcastRoot";
        Object handler = new Object() {
            @HandleDocument(source = io.fluxzero.sdk.tracking.handling.DocumentSource.MODEL_STATE)
            Root rewrite(Root root) { return root; }
        };
        var first = reader.register(handler, HandlerFilter.ALWAYS_HANDLE);
        var second = reader.register(handler, HandlerFilter.ALWAYS_HANDLE);
        assertThrows(DeserializationException.class, () -> reader.read(List.of(source), topic, serializer).toList());
        first.cancel();
        first.cancel();
        assertThrows(DeserializationException.class, () -> reader.read(List.of(source), topic, serializer).toList());
        second.cancel();
        assertEquals(outputs, reader.read(List.of(source), topic, serializer).count());
        reader.register(handler, (type, method) -> false);
        assertEquals(outputs, reader.read(List.of(source), topic, serializer).count());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void graphHandlerRetainsAdditionalLogicalPayloadAndMessageParameters(boolean async) {
        fixture(async).registerCasters(new MoveName()).registerHandlers(new Object() {
            @HandleDocument
            void read(Graph<Root> graph, Root root, io.fluxzero.sdk.common.serialization.DeserializingMessage message) {
                assertEquals(root, graph.get());
                assertEquals(ROOT_TYPE, message.getType());
                assertEquals(1, message.getSerializedObject().getData().getRevision());
                assertInstanceOf(Root.class, message.getPayload());
                Fluxzero.publishEvent(root.details().name());
            }
        }).whenExecuting(DocumentGraphUpcastingTest::indexLegacyGraph)
                .expectOnlyEvents("Legacy name").expectNoErrors();
    }

    @Test
    void descendantUsesOriginalCompositionAfterRootCasterRemovesItsPath() throws Exception {
        var rootCaster = new MoveName();
        var childCaster = new MoveValue();
        var serializer = new JacksonSerializer(List.of(rootCaster, childCaster));
        ObjectNode json = serializer.getObjectMapper().createObjectNode().put("id", "root").put("name", "Legacy name");
        json.putArray("children").addObject().put("id", "child").put("oldValue", "Legacy child");
        var manifest = new ModelGraphDocumentManifest(41L, List.of("UpcastRoot", "UpcastChild"),
                List.of(ROOT_TYPE, Child.class.getName()), List.of("children"), List.of(
                new ModelGraphDocumentManifest.Node("root", 0, 0, 0, -1, -1, 0),
                new ModelGraphDocumentManifest.Node("child", 1, 1, 0, 0, 0, 0)));
        SerializedMessage source = new SerializedMessage(serializer.serialize(json).withType(ROOT_TYPE).withRevision(0),
                Metadata.of(ModelGraphDocumentManifest.METADATA_KEY, manifest.serialize()), "root", 0L);
        var reader = new DocumentMessageReader();
        reader.register(new GraphReader(), HandlerFilter.ALWAYS_HANDLE);
        var message = reader.read(List.of(source), COLLECTION, serializer).findFirst().orElseThrow();
        var resolver = new MaterializedGraphParameterResolver(serializer, () -> mock(ModelRepository.class),
                () -> List.of(Root.class, Child.class));
        var method = GraphReader.class.getDeclaredMethod("read", Graph.class);
        Graph<?> graph = (Graph<?>) resolver.resolve(method.getParameters()[0], method.getAnnotation(HandleDocument.class))
                .apply(message);
        assertEquals(new Root("root", new Details("Legacy name")), graph.get());
        assertEquals(new Child("child", "Legacy child"), graph.children(Child.class).getFirst().get());
        assertEquals(1, rootCaster.calls.get());
        assertEquals(1, childCaster.calls.get());
        assertEquals("Legacy child", graph.children(Child.class).getFirst().get().value());
        assertEquals(1, childCaster.calls.get());
    }

    @Test
    void migrationPreservesRootMetadataAndTextIndexWithChildrenAndRegeneratesExclusions() throws Exception {
        var rootCaster = new MoveName();
        var childCaster = new MoveValue();
        var serializer = new JacksonSerializer(List.of(rootCaster, childCaster));
        ObjectNode json = serializer.getObjectMapper().createObjectNode().put("id", "root").put("name", "Legacy name");
        json.putArray("children").addObject().put("id", "child").put("oldValue", "Legacy child");
        var manifest = new ModelGraphDocumentManifest(41L, List.of("UpcastRoot", "UpcastChild"),
                List.of(ROOT_TYPE, Child.class.getName()), List.of("children"), List.of(
                new ModelGraphDocumentManifest.Node("root", 0, 0, 0, -1, -1, 0),
                new ModelGraphDocumentManifest.Node("child", 1, 1, 0, 0, 0, 0)));
        var metadata = Metadata.of("custom", "retained-secret",
                io.fluxzero.common.search.SearchExclusions.METADATA_KEY, java.util.Map.of("details/name", true),
                ModelGraphDocumentManifest.METADATA_KEY, manifest.serialize());
        var stored = serializer.toDocument(json, "root", COLLECTION, null, null, metadata);
        var entries = new java.util.LinkedHashMap<>(stored.deserializeDocument().getEntries());
        io.fluxzero.common.search.SearchExclusions.addTo(entries, List.of("details/name"));
        stored = new SerializedDocument(stored.deserializeDocument().toBuilder().entries(entries).build());
        assertTrue(stored.getMetadata().containsKey(io.fluxzero.common.search.SearchExclusions.METADATA_KEY));
        SerializedMessage source = new SerializedMessage(stored.getDocument().withType(ROOT_TYPE).withRevision(0),
                Metadata.of(ModelGraphDocumentManifest.METADATA_KEY, manifest.serialize()), "root", 0L);
        var reader = new DocumentMessageReader();
        reader.register(new GraphReader(), HandlerFilter.ALWAYS_HANDLE);
        var message = reader.read(List.of(source), COLLECTION, serializer).findFirst().orElseThrow();
        var resolver = new MaterializedGraphParameterResolver(serializer, () -> mock(ModelRepository.class),
                () -> List.of(Root.class, Child.class));
        var method = GraphReader.class.getDeclaredMethod("read", Graph.class);
        Graph<?> graph = (Graph<?>) resolver.resolve(method.getParameters()[0], method.getAnnotation(HandleDocument.class))
                .apply(message);
        assertEquals(new Root("root", new Details("Legacy name")), graph.get());
        assertEquals(new Child("child", "Legacy child"), graph.children(Child.class).getFirst().get());
        assertEquals(1, rootCaster.calls.get());
        assertEquals(1, childCaster.calls.get());
        assertEquals("Legacy child", graph.children(Child.class).getFirst().get().value());
        assertEquals(1, childCaster.calls.get());
        var migrated = MaterializedGraphDocumentMigration.create(graph, message, serializer).orElseThrow().replacement();
        assertEquals("retained-secret", migrated.getMetadata().get("custom"));
        assertFalse(migrated.getMetadata().containsKey(io.fluxzero.common.search.SearchExclusions.METADATA_KEY));
        assertTrue(io.fluxzero.common.api.search.constraints.ContainsConstraint.contains("retained-secret", "$metadata/custom")
                .matches(migrated.deserializeDocument()));
        assertEquals(2, ModelGraphDocumentManifest.from(migrated).orElseThrow().nodes().size());
    }

    @Test
    void failedRemoteRegistrationDoesNotLeakDefinitionsOrRefcounts() {
        var repository = mock(ModelRepository.class);
        org.mockito.Mockito.when(repository.registerGraphProjection(Root.class, false)).thenReturn(
                java.util.concurrent.CompletableFuture.failedFuture(new IllegalStateException("Unavailable")));
        var reader = new DocumentMessageReader();
        assertThrows(java.util.concurrent.CompletionException.class,
                () -> reader.register(new GraphReader(), HandlerFilter.ALWAYS_HANDLE, repository));
        assertFalse(reader.readsGraphs(COLLECTION));
        Object replacement = new Object() {
            @HandleDocument void handle(Graph<ReplacementRoot> root) { }
        };
        var registration = reader.register(replacement, HandlerFilter.ALWAYS_HANDLE);
        assertTrue(reader.readsGraphs(COLLECTION));
        registration.cancel();
        assertFalse(reader.readsGraphs(COLLECTION));
    }

    @Model(searchable = true, graphProjection = @GraphProjection(collection = COLLECTION))
    record ReplacementRoot(@EntityId String id) { }

    private static TestFixture fixture(boolean async) {
        return async ? TestFixture.createAsync() : TestFixture.create();
    }

    private static void indexLegacyGraph(Fluxzero fluxzero) {
        var serializer = (JacksonSerializer) fluxzero.documentStore().getSerializer();
        fluxzero.client().getSearchClient().index(List.of(legacyGraph(serializer)), Guarantee.STORED, false).join();
    }

    private static SerializedDocument legacyGraph(JacksonSerializer serializer) {
        ObjectNode json = serializer.getObjectMapper().createObjectNode().put("id", "root").put("name", "Legacy name");
        var root = new SerializedDocument(serializer.toDocument(json, "root", "roots", null, null, Metadata.empty())
                .deserializeDocument().toBuilder().type(ROOT_TYPE).revision(0).build());
        return ModelGraphDocumentStitcher.stitch(List.of(root), List.of(), Map.of("root", root),
                Map.of("root", "UpcastRoot"), ModelGraphComposition.builder().build(), 41L)
                .getFirst().withCollection(COLLECTION);
    }

    @Model(searchable = true, name = "UpcastRoot", graphProjection = @GraphProjection(mode = io.fluxzero.sdk.modeling.GraphProjectionMode.ASYNC, collection = COLLECTION))
    @Revision(1)
    record Root(@EntityId String id, Details details) {
        @io.fluxzero.common.search.Facet
        OwnerId owner() { return new OwnerId(details.name()); }
    }
    static class OwnerId extends io.fluxzero.sdk.modeling.Id<Object> {
        OwnerId(String id) { super(id, "own-"); }
    }
    record Details(String name) {}

    @Model(searchable = false, name = "UpcastChild")
    @Revision(1)
    record Child(@EntityId String id, String value) {}

    static class MoveValue {
        final AtomicInteger calls = new AtomicInteger();
        @Upcast(type = "io.fluxzero.sdk.persisting.search.DocumentGraphUpcastingTest$Child", revision = 0)
        JsonNode move(ObjectNode child) {
            calls.incrementAndGet();
            child.set("value", child.remove("oldValue"));
            return child;
        }
    }

    static class MoveName {
        final AtomicInteger calls = new AtomicInteger();
        @Upcast(type = ROOT_TYPE, revision = 0)
        JsonNode move(ObjectNode root) {
            calls.incrementAndGet();
            JsonNode name = root.remove("name");
            if (name == null) { throw new IllegalArgumentException("Legacy name was already consumed"); }
            root.remove("children");
            root.putObject("details").set("name", name);
            return root;
        }
    }

    record SplitRoot(int outputs) {
        @Upcast(type = ROOT_TYPE, revision = 0)
        Stream<Data<JsonNode>> split(Data<ObjectNode> data) {
            ObjectNode root = data.getValue();
            root.putObject("details").set("name", root.remove("name"));
            return Stream.generate(() -> data.<JsonNode>map(ignored -> root).withRevision(1)).limit(outputs);
        }
    }

    @Consumer(name = "graph-reader")
    static class GraphReader {
        @HandleDocument
        void read(Graph<Root> graph) { Fluxzero.publishEvent("graph:" + graph.get().details().name()); }
    }

    @Consumer(name = "ordinary-reader")
    static class OrdinaryReader {
        @HandleDocument(COLLECTION)
        void ordinary(Root root) { Fluxzero.publishEvent("ordinary:" + root.details().name()); }
    }

    @Consumer(name = "mixed-reader")
    static class MixedReader {
        @HandleDocument
        void graph(Graph<Root> graph) { Fluxzero.publishEvent("graph:" + graph.get().details().name()); }
        @HandleDocument(COLLECTION)
        void ordinary(Root root) { Fluxzero.publishEvent("ordinary:" + root.details().name()); }
    }
}
