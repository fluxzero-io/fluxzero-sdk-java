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

package io.fluxzero.sdk.persisting.search;

import io.fluxzero.common.Guarantee;
import io.fluxzero.common.api.search.CreateAuditTrail;
import io.fluxzero.common.api.search.SearchCollection;
import io.fluxzero.common.api.search.SearchCollectionType;
import io.fluxzero.common.api.search.SetCollectionRetention;
import io.fluxzero.common.api.search.bulkupdate.DeleteDocument;
import io.fluxzero.common.api.search.bulkupdate.IndexDocument;
import io.fluxzero.common.application.DecryptingPropertySource;
import io.fluxzero.common.application.PropertySource;
import io.fluxzero.common.application.SimplePropertySource;
import io.fluxzero.common.encryption.DefaultEncryption;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.common.AsyncCompletionScope;
import io.fluxzero.sdk.common.serialization.jackson.JacksonSerializer;
import io.fluxzero.sdk.configuration.DefaultFluxzero;
import io.fluxzero.sdk.configuration.client.Client;
import io.fluxzero.sdk.configuration.client.LocalClient;
import io.fluxzero.sdk.modeling.Aggregate;
import io.fluxzero.sdk.modeling.EntityId;
import io.fluxzero.sdk.modeling.EntityMetadata;
import io.fluxzero.sdk.modeling.Model;
import io.fluxzero.sdk.modeling.ModelPersistence;
import io.fluxzero.sdk.modeling.SearchSettings;
import io.fluxzero.sdk.persisting.eventsourcing.Apply;
import io.fluxzero.sdk.persisting.search.client.LocalDocumentHandlerRegistry;
import io.fluxzero.sdk.persisting.repository.ModelRepository;
import io.fluxzero.sdk.persisting.search.client.SearchClient;
import io.fluxzero.sdk.test.TestFixture;
import io.fluxzero.sdk.tracking.handling.Stateful;
import lombok.SneakyThrows;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Properties;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeast;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class CollectionRetentionTest {
    private static final Instant now = Instant.parse("2026-01-31T00:00:00Z");

    private final SearchClient searchClient = mock(SearchClient.class);
    private final Client client = mock(Client.class);
    private DocumentStore subject;

    @BeforeEach
    void setUp() {
        when(client.getSearchClient()).thenReturn(searchClient);
        when(searchClient.index(anyList(), any(), anyBoolean())).thenReturn(CompletableFuture.completedFuture(null));
        when(searchClient.bulkUpdate(any(), any())).thenReturn(CompletableFuture.completedFuture(null));
        when(searchClient.setCollectionRetention(any())).thenReturn(CompletableFuture.completedFuture(null));
        when(searchClient.deleteCollection(anyString(), any())).thenReturn(CompletableFuture.completedFuture(null));
        when(searchClient.getSearchCollectionsAsync()).thenReturn(CompletableFuture.completedFuture(List.of()));
        subject = new DefaultDocumentStore(client, new JacksonSerializer(), mock(LocalDocumentHandlerRegistry.class));
    }

    @Test
    void annotatedRetentionIsSentOnceOnFirstWrite() {
        subject.index(new Minute("a", now), "a", "minutes").join();
        subject.index(new Minute("b", now), "b", Minute.class).join();
        assertEquals(List.of(retention("minutes", Duration.ofDays(7), Guarantee.STORED)), sentRetentions());
    }

    @Test
    void annotatedRetentionIsSentForCollectionsAndBulkUpdates() {
        subject.index(List.of(new Minute("a", now)), "minutes", "id", "end", "end").join();
        subject.bulkUpdate(List.of(new IndexDocument(new Disabled("a"), "a", "disabled", null, null)),
                           Guarantee.STORED).join();
        assertEquals(List.of(retention("minutes", Duration.ofDays(7), Guarantee.STORED),
                             retention("disabled", null, Guarantee.STORED)), sentRetentions());
    }

    @Test
    void annotationDoesNotApplyToOtherCollections() {
        subject.index(new Minute("a", now), "a", "hours").join();
        assertEquals(List.of(), sentRetentions());
        subject.index(new Minute("a", now), "a", "minutes").join();
        assertEquals(1, sentRetentions().size());
    }

    @Test
    void typeWithoutRetentionLeavesTheCurrentSetting() {
        subject.index(new Unspecified("a"), "a", "unspecified").join();
        subject.index("text", "a", "minutes").join();
        assertEquals(List.of(), sentRetentions());
    }

    @Test
    void explicitRetentionTakesPrecedenceOverAnnotation() {
        subject.setRetentionTime("minutes", Duration.ofDays(90)).join();
        subject.index(new Minute("a", now), "a", "minutes").join();
        assertEquals(List.of(retention("minutes", Duration.ofDays(90), Guarantee.STORED)), sentRetentions());
        subject.setRetentionTime(Minute.class, null).join();
        assertEquals(retention("minutes", null, Guarantee.STORED), sentRetentions().getLast());
    }

    @Test
    void annotatedRetentionIsSentAgainAfterDeletingTheCollection() {
        subject.index(new Minute("a", now), "a", "minutes").join();
        subject.deleteCollection("minutes").join();
        subject.index(new Minute("a", now), "a", "minutes").join();
        assertEquals(2, sentRetentions().size());
    }

    @Test
    void annotationDoesNotReplaceExplicitRetentionAfterDeletingTheCollection() {
        subject.setRetentionTime("minutes", Duration.ofDays(90)).join();
        subject.deleteCollection("minutes").join();
        subject.index(new Minute("a", now), "a", "minutes").join();
        assertEquals(List.of(retention("minutes", Duration.ofDays(90), Guarantee.STORED)), sentRetentions());
    }

    @Test
    void annotatedRetentionOfModelOnlyRemovesItsSearchDocument() {
        TestFixture.create().atFixedTime(now)
                .givenCommands(new CreateVisit("old", now.minus(Duration.ofDays(8))), new CreateVisit("new", now))
                .whenApplying(fc -> Fluxzero.search(Visit.class).<Visit>fetchAll().stream().map(Visit::id).toList())
                .expectResult(List.of("new"))
                .expectThat(fc -> assertEquals("old", Fluxzero.loadModel("old", Visit.class).get().id()));
    }

    @Test
    void explicitRetentionTakesPrecedenceOverAnnotatedModel() {
        TestFixture.create().atFixedTime(now)
                .given(fc -> fc.documentStore().setRetentionTime(Visit.class, Duration.ofDays(30)).join())
                .givenCommands(new CreateVisit("old", now.minus(Duration.ofDays(8))))
                .whenApplying(fc -> Fluxzero.search(Visit.class).count())
                .expectResult(1L);
    }

    @Test
    void annotatedRetentionRequiresEventSourcedModel() {
        var failure = assertThrows(RuntimeException.class, () -> EntityMetadata.validate(InvalidModel.class));
        assertTrue(failure.getMessage().contains("requires event-sourced persistence"), failure::getMessage);
        failure = assertThrows(RuntimeException.class, () -> EntityMetadata.validate(InvalidValue.class));
        assertTrue(failure.getMessage().contains("7 days"), failure::getMessage);
    }

    @Test
    void failedAnnotatedRetentionDoesNotFailTheWrite() {
        when(searchClient.setCollectionRetention(any())).thenReturn(
                CompletableFuture.failedFuture(new UnsupportedOperationException("old runtime")));
        assertDoesNotThrow(() -> AsyncCompletionScope.runAndAwaitBeforeCommit(
                () -> subject.index(new Minute("a", now), "a", "minutes")));
        verify(searchClient).index(anyList(), any(), anyBoolean());
    }

    @Test
    void writeDoesNotWaitForAnnotatedRetention() {
        when(searchClient.setCollectionRetention(any())).thenReturn(new CompletableFuture<>());
        assertTimeoutPreemptively(Duration.ofSeconds(10), () -> AsyncCompletionScope.runAndAwaitBeforeCommit(
                () -> subject.index(new Minute("a", now), "a", "minutes")));
    }

    @Test
    void failedExplicitRetentionIsReported() {
        when(searchClient.setCollectionRetention(any())).thenReturn(
                CompletableFuture.failedFuture(new UnsupportedOperationException("old runtime")));
        assertTrue(subject.setRetentionTime("minutes", Duration.ofDays(7)).isCompletedExceptionally());
    }

    @Test
    void invalidRetentionIsRejected() {
        assertThrows(IllegalArgumentException.class, () -> subject.setRetentionTime("minutes", Duration.ZERO));
        assertThrows(IllegalArgumentException.class, () -> subject.setRetentionTime(Settings.class, Duration.ofDays(7)));
        assertEquals(List.of(), sentRetentions());
    }

    @Test
    void invalidAnnotatedRetentionDoesNotFailTheWrite() {
        subject.index(new Invalid("a"), "a", Invalid.class).join();
        subject.index(new Missing("a"), "a", Missing.class).join();
        verify(searchClient, times(2)).index(anyList(), any(), anyBoolean());
        assertEquals(List.of(), sentRetentions());
    }

    @Test
    void collectionThatHoldsModelStateIsRejectedByName() {
        String collection = subject.determineCollection(Settings.class);
        ((DefaultDocumentStore) subject).configureModelGraphSupport(
                mock(ModelRepository.class), () -> List.of(Task.class, Settings.class));
        assertThrows(IllegalArgumentException.class, () -> subject.setRetentionTime(collection, Duration.ofDays(7)));
        assertThrows(IllegalArgumentException.class, () -> subject.setRetentionTime(Total.class, Duration.ofDays(7)));
        subject.setRetentionTime(Task.class, Duration.ofDays(7)).join();
        assertEquals(1, sentRetentions().size());
    }

    @Test
    void retentionCanAlwaysBeDisabled() {
        subject.setRetentionTime(Settings.class, null).join();
        subject.setRetentionTime(Total.class, null).join();
        assertEquals(2, sentRetentions().size());
        assertDoesNotThrow(() -> EntityMetadata.validate(Former.class));
    }

    @Test
    void annotationDisablesEarlierRetentionOfAModelThatIsNoLongerEventSourced() {
        TestFixture.create().atFixedTime(now)
                .given(fc -> setRetention(fc, Former.class))
                .givenCommands(new CreateFormer("old", now.minus(Duration.ofDays(8))))
                .givenCommands(new CreateFormer("new", now))
                .whenApplying(fc -> Fluxzero.search(Former.class).count())
                .expectResult(2L);
    }

    @Test
    void retentionNeverRemovesTheStateOfModels() {
        TestFixture.create().atFixedTime(now)
                .givenCommands(new CreateDraft("old", now.minus(Duration.ofDays(8))))
                .givenDocument(new Minute("expired", now), "expired", "drafts", now.minus(Duration.ofDays(8)))
                .given(fc -> setRetention(fc, Draft.class))
                .whenApplying(fc -> Fluxzero.search("drafts").streamHits().map(SearchHit::getId).toList())
                .expectResult(List.of("old"));
    }

    @Test
    void retentionIsConfiguredPerNamespace() {
        SearchClient otherClient = mock(SearchClient.class);
        when(otherClient.index(anyList(), any(), anyBoolean())).thenReturn(CompletableFuture.completedFuture(null));
        when(otherClient.setCollectionRetention(any())).thenReturn(CompletableFuture.completedFuture(null));
        Client namespaced = mock(Client.class);
        when(namespaced.getSearchClient()).thenReturn(otherClient);
        when(client.forNamespace("other")).thenReturn(namespaced);
        subject.index(new Minute("a", now), "a", "minutes").join();
        subject.forNamespace("other").index(new Minute("a", now), "a", "minutes").join();
        verify(otherClient).setCollectionRetention(any());
        assertEquals(1, sentRetentions().size());
    }

    @Test
    void annotatedRetentionMayUseAProperty() {
        assertDoesNotThrow(() -> EntityMetadata.validate(Configurable.class));
        assertDoesNotThrow(() -> subject.determineCollection(Configurable.class), "Only required when it is sent");
        TestFixture.create().withProperty("task.retention", "P7D").atFixedTime(now)
                .givenCommands(new CreateConfigurable("old", now.minus(Duration.ofDays(8))))
                .givenCommands(new CreateConfigurable("new", now))
                .whenApplying(fc -> Fluxzero.search(Configurable.class).<Configurable>fetchAll().stream()
                        .map(Configurable::id).toList())
                .expectResult(List.of("new"));
    }

    @Test
    void typesWithoutRetentionDoNotRequireTheirCollection() {
        subject.index(new Unresolved("a"), "a", "elsewhere", now).join();
        assertEquals(List.of(), sentRetentions());
    }

    @Test
    void emptyPropertyDefaultMeansNoRetention() {
        subject.index(new OptionalRetention("a"), "a", "optional").join();
        assertEquals(List.of(), sentRetentions());
    }

    @Test
    void retentionOfAComposedAnnotationIsUsed() {
        subject.index(new Composed("a"), "a", "temporary").join();
        assertEquals(List.of(Duration.ofDays(2).getSeconds()), sentRequests().stream()
                .map(SetCollectionRetention::getRetentionTimeInSeconds).toList());
    }

    @Test
    void reindexSendsAnnotatedRetentionToo() {
        TestFixture.create().withProperty("task.retention", "P7D").atFixedTime(now)
                .givenCommands(new CreateConfigurable("a", now))
                .given(fc -> fc.documentStore().deleteCollection(Configurable.class).join()) // removes the setting too
                .given(fc -> Fluxzero.loadGraph("a", Configurable.class).reindex())
                .given(fc -> Fluxzero.index(new Minute("expired", now), "expired",
                                            fc.documentStore().determineCollection(Configurable.class),
                                            now.minus(Duration.ofDays(8))).join())
                .whenApplying(fc -> Fluxzero.search(Configurable.class).streamHits().map(SearchHit::getId).toList())
                .expectResult(List.of("a"));
    }

    @Test
    void onlyEventSourcedModelsAreIncluded() {
        ((DefaultDocumentStore) subject).configureModelGraphSupport(
                mock(ModelRepository.class), () -> List.of(Task.class));
        subject.setRetentionTime(Task.class, Duration.ofDays(7)).join();
        subject.setRetentionTime(subject.determineCollection(Task.class), Duration.ofDays(7)).join();
        subject.setRetentionTime("minutes", Duration.ofDays(7)).join();
        assertEquals(List.of(List.of("Task"), List.of("Task"), List.of()), sentRequests().stream()
                .map(SetCollectionRetention::getModelTypes).toList());
    }

    @Test
    void unusableModelDoesNotPreventRetentionOfOtherCollections() {
        ((DefaultDocumentStore) subject).configureModelGraphSupport(
                mock(ModelRepository.class), () -> List.of(UnresolvedModel.class, Task.class));
        subject.setRetentionTime(Task.class, Duration.ofDays(7)).join();
        assertEquals(List.of("Task"), sentRequests().getFirst().getModelTypes());
    }

    @Test
    void namespacedStoreKnowsModelsThatAreConfiguredLater() {
        Client namespaced = mock(Client.class);
        when(namespaced.getSearchClient()).thenReturn(searchClient);
        when(client.forNamespace("other")).thenReturn(namespaced);
        DocumentStore other = subject.forNamespace("other");
        ((DefaultDocumentStore) subject).configureModelGraphSupport(
                mock(ModelRepository.class), () -> List.of(Task.class));
        other.setRetentionTime(subject.determineCollection(Task.class), Duration.ofDays(7)).join();
        assertEquals(List.of("Task"), sentRequests().getFirst().getModelTypes());
    }

    @Test
    void annotationDoesNotApplyToStatefulHandlers() {
        subject.index(new SearchableFirst("a"), "a", SearchableFirst.class).join();
        subject.index(new StatefulFirst("a"), "a", StatefulFirst.class).join();
        assertEquals(List.of(), sentRetentions());
    }

    @Test
    void annotatedCollectionUsesTheModelNamePrefixOfTheStore() {
        Client client = mock(Client.class);
        when(client.getSearchClient()).thenReturn(searchClient);
        var store = new DefaultDocumentStore(client, new JacksonSerializer(), mock(LocalDocumentHandlerRegistry.class),
                                             "shop.");
        store.sendDeclaredRetention(Visit.class, store.determineCollection(Visit.class));
        assertEquals(List.of(store.determineCollection(Visit.class)),
                     sentRetentions().stream().map(Retention::collection).toList());
    }

    @Test
    void propertyReplacesAnnotation() {
        withProperties("""
                fluxzero.search.retention.minutes=P30D
                fluxzero.search.retention.hours=P90D
                fluxzero.search.retention.disabled=
                """, () -> {
            subject.index("any type", "a", "hours").join();
            subject.index(new Minute("a", now), "a", "hours").join();
            subject.index(new Minute("a", now), "a", "minutes").join();
            subject.index(new Disabled("a"), "a", "disabled").join();
        });
        assertEquals(List.of(retention("hours", Duration.ofDays(90), Guarantee.STORED),
                             retention("minutes", Duration.ofDays(30), Guarantee.STORED),
                             retention("disabled", null, Guarantee.STORED)), sentRetentions());
    }

    @Test
    void propertyDisablesAnnotatedRetention() {
        withProperties("fluxzero.search.retention.minutes=-", () ->
                subject.index(new Minute("a", now), "a", "minutes").join());
        assertEquals(List.of(retention("minutes", null, Guarantee.STORED)), sentRetentions());
    }

    @Test
    void invalidPropertyLeavesTheCurrentRetention() {
        withProperties("fluxzero.search.retention.minutes=30 days", () -> {
            subject.index(new Minute("a", now), "a", "minutes").join();
            subject.index(new Minute("b", now), "b", "minutes").join();
        });
        verify(searchClient, times(2)).index(anyList(), any(), anyBoolean());
        assertEquals(List.of(), sentRetentions());
    }

    @Test
    void unreadablePropertyLeavesTheCurrentRetention() {
        withProperties(name -> {
            if (name.startsWith("fluxzero.search.retention.")) {
                throw new IllegalStateException("mock");
            }
            return null;
        }, () -> {
            subject.index(new Minute("a", now), "a", "minutes").join();
            subject.deleteCollection("minutes").join();
            subject.index(new Minute("a", now), "a", "minutes").join();
        });
        assertEquals(List.of(), sentRetentions());
    }

    @Test
    void propertyOfApplicationIsUsedOutsideItsContext() {
        var fluxzero = DefaultFluxzero.builder().disableShutdownHook()
                .replacePropertySource(existing -> name -> name.equals("fluxzero.search.retention.minutes") ? "P30D"
                        : existing.get(name)).build(LocalClient.newInstance());
        try {
            for (var store : List.of(fluxzero.documentStore(), fluxzero.documentStore().forNamespace("other"))) {
                store.index(new Minute("a", null), "a", "minutes", Instant.now().minus(Duration.ofDays(8))).join();
                assertEquals(1L, store.search("minutes").count());
            }
        } finally {
            fluxzero.close(true);
        }
    }

    @Test
    void encryptedPropertiesOfApplicationAreSupported() {
        var encryption = new DefaultEncryption();
        var encrypted = Map.of("fluxzero.search.retention.minutes", encryption.encrypt("P30D"),
                               "fluxzero.search.storage.logins", encryption.encrypt("auditTrail"),
                               "minutes.collection", encryption.encrypt("prod-minutes"));
        var fluxzero = DefaultFluxzero.builder().disableShutdownHook().replacePropertySource(
                existing -> new DecryptingPropertySource(
                        new SimplePropertySource(encrypted).andThen(existing), encryption))
                .build(LocalClient.newInstance());
        var raw = DefaultFluxzero.builder().disableShutdownHook().replacePropertySource(
                existing -> new SimplePropertySource(encrypted).andThen(new SimplePropertySource(
                        Map.of("ENCRYPTION_KEY", encryption.getEncryptionKey()))).andThen(existing))
                .build(LocalClient.newInstance());
        try {
            for (var application : List.of(fluxzero, raw)) {
                var store = application.documentStore();
                Instant expired = Instant.now().minus(Duration.ofDays(8));
                store.index(new Minute("a", null), "a", "minutes", expired).join();
                store.index(new ConfiguredMinute("a"), "a", "prod-minutes", expired).join();
                store.index("login", "a", "logins").join();
                assertEquals(1L, store.search("minutes").count());
                assertEquals(0L, store.search("prod-minutes").count());
                assertTrue(store.getSearchCollections().contains(
                        new SearchCollection("logins", SearchCollectionType.auditTrail)));
            }
        } finally {
            fluxzero.close(true);
            raw.close(true);
        }
    }

    @Test
    void propertyAppliesToMovedDocumentsButNotToSnapshots() {
        when(searchClient.move(any(), any(), any(), any())).thenReturn(CompletableFuture.completedFuture(null));
        when(searchClient.move(any(), any(), any())).thenReturn(CompletableFuture.completedFuture(null));
        withProperties(name -> name.startsWith("fluxzero.search.retention.") ? "P7D" : null, () -> {
            subject.moveDocument("a", "minutes", "archive", Guarantee.STORED).join();
            subject.search("minutes").move("history").join();
            subject.index("snapshot", "a", "$snapshots").join();
        });
        assertEquals(List.of("archive", "history"), sentRetentions().stream().map(Retention::collection).toList());
    }

    @Test
    void explicitRetentionTakesPrecedenceOverProperty() {
        withProperties("fluxzero.search.retention.minutes=P30D", () -> {
            subject.setRetentionTime("minutes", Duration.ofDays(90)).join();
            subject.index(new Minute("a", now), "a", "minutes").join();
        });
        assertEquals(List.of(retention("minutes", Duration.ofDays(90), Guarantee.STORED)), sentRetentions());
    }

    @Test
    void propertyReplacesAnnotationOfModel() {
        String collection = subject.determineCollection(Visit.class);
        TestFixture.create().withProperty("fluxzero.search.retention." + collection, "P30D").atFixedTime(now)
                .givenCommands(new CreateVisit("old", now.minus(Duration.ofDays(31))))
                .givenCommands(new CreateVisit("new", now.minus(Duration.ofDays(8))))
                .whenApplying(fc -> Fluxzero.search(Visit.class).<Visit>fetchAll().stream().map(Visit::id).toList())
                .expectResult(List.of("new"));
    }

    @Test
    void propertiesSupportAnyCollectionName() {
        var names = List.of("my-items", "Foo Bar", "a:b=c", "com.example/Outer$Inner", "$x", "#1", "100%", "${x}", "*",
                            "back\\slash", "'quotes\"", "caf\u00e9 \ud83d\ude80", "retention.x");
        withProperties("""
                fluxzero.search.retention.my-items=P1D
                fluxzero.search.retention.Foo\\ Bar=P2D
                fluxzero.search.retention.a\\:b\\=c=P3D
                fluxzero.search.retention.com.example/Outer$Inner=P4D
                fluxzero.search.retention.$x=P5D
                fluxzero.search.retention.#1=P6D
                fluxzero.search.retention.100%=P7D
                fluxzero.search.retention.${x}=P8D
                fluxzero.search.retention.*=P9D
                fluxzero.search.retention.back\\\\slash=P10D
                fluxzero.search.retention.'quotes"=P11D
                fluxzero.search.retention.caf\\u00e9\\ \\ud83d\\ude80=P12D
                fluxzero.search.retention.retention.x=P13D
                """, () -> names.forEach(name -> subject.index("any type", "a", name).join()));
        assertEquals(IntStream.range(0, names.size()).mapToObj(
                             i -> retention(names.get(i), Duration.ofDays(i + 1), Guarantee.STORED)).toList(),
                     sentRetentions());
    }

    @Test
    void collectionBecomesAuditTrailBeforeItsFirstDocumentIsWritten() {
        var created = new CompletableFuture<Void>();
        when(searchClient.createAuditTrail(any())).thenAnswer(invocation -> {
            created.completeAsync(() -> {
                verify(searchClient, never()).index(anyList(), any(), anyBoolean());
                return null;
            });
            return created;
        });
        withProperties("""
                fluxzero.search.storage.logins=auditTrail
                fluxzero.search.retention.logins=P365D
                fluxzero.search.storage.minutes=regular
                """, () -> {
            subject.index("login", "a", "logins").join();
            subject.index("login", "b", "logins").join();
            subject.index(new Unspecified("a"), "a", "minutes").join();
        });
        verify(searchClient).createAuditTrail(auditTrail("logins", Duration.ofDays(365).getSeconds()));
        assertEquals(List.of(retention("logins", Duration.ofDays(365), Guarantee.STORED)), sentRetentions());
    }

    @Test
    void collectionBecomesAuditTrailBeforeRetentionOrMove() {
        when(searchClient.createAuditTrail(any())).thenReturn(CompletableFuture.completedFuture(null));
        when(searchClient.move(any(), any(), any(), any())).thenReturn(CompletableFuture.completedFuture(null));
        withProperties("""
                fluxzero.search.storage.logins=audittrail
                fluxzero.search.storage.archive=auditTrail
                """, () -> {
            subject.setRetentionTime("logins", Duration.ofDays(7)).join();
            subject.moveDocument("a", "logins", "archive", Guarantee.STORED).join();
        });
        InOrder order = inOrder(searchClient);
        order.verify(searchClient).createAuditTrail(auditTrail("logins", Duration.ofDays(7).getSeconds()));
        order.verify(searchClient).setCollectionRetention(any());
        order.verify(searchClient).createAuditTrail(auditTrail("archive", null));
        order.verify(searchClient).move(any(), any(), any(), any());
    }

    @Test
    void existingCollectionKeepsItsStorageType() {
        when(searchClient.getSearchCollectionsAsync()).thenReturn(CompletableFuture.completedFuture(List.of(
                new SearchCollection("logins", SearchCollectionType.auditTrail),
                new SearchCollection("minutes", SearchCollectionType.regular))));
        withProperties("""
                fluxzero.search.storage.logins=auditTrail
                fluxzero.search.storage.minutes=auditTrail
                """, () -> {
            subject.index("login", "a", "logins").join();
            subject.index(new Minute("a", now), "a", "minutes").join();
        });
        verify(searchClient, never()).createAuditTrail(any());
        verify(searchClient, times(2)).index(anyList(), any(), anyBoolean());
    }

    @Test
    void writesFollowTheAuditTrailInOrderWithoutBlocking() {
        var collections = new CompletableFuture<List<SearchCollection>>();
        var creation = new CompletableFuture<Void>();
        when(searchClient.getSearchCollectionsAsync()).thenReturn(collections);
        when(searchClient.createAuditTrail(any())).thenReturn(creation);
        withProperties("""
                fluxzero.search.storage.logins=auditTrail
                fluxzero.search.retention.logins=P7D
                """, () -> {
            var writes = IntStream.range(0, 5).mapToObj(i -> i % 2 == 0 ? subject.index("login", "" + i, "logins")
                    : subject.bulkUpdate(List.of(new IndexDocument("login", "" + i, "logins", null, null)),
                                         Guarantee.STORED)).toList();
            subject.index("other", "a", "others").join();
            verify(searchClient, times(1)).index(anyList(), any(), anyBoolean());

            collections.complete(List.of());
            assertTrue(writes.stream().noneMatch(CompletableFuture::isDone));
            creation.complete(null);
            writes.forEach(CompletableFuture::join);
        });
        InOrder order = inOrder(searchClient);
        order.verify(searchClient).createAuditTrail(auditTrail("logins", Duration.ofDays(7).getSeconds()));
        order.verify(searchClient).setCollectionRetention(any());
        for (int i = 0; i < 5; i++) {
            String id = "" + i;
            if (i % 2 == 0) {
                order.verify(searchClient).index(argThat(d -> d.getFirst().getId().equals(id)), any(), anyBoolean());
            } else {
                order.verify(searchClient).bulkUpdate(
                        argThat(u -> u.iterator().next().getId().equals(id)), any());
            }
        }
    }

    @Test
    void waitingOperationIsNotOvertakenOnItsOtherCollections() {
        var creation = new CompletableFuture<Void>();
        when(searchClient.createAuditTrail(any())).thenReturn(creation);
        withProperties("fluxzero.search.storage.logins=auditTrail", () -> {
            subject.bulkUpdate(List.of(new DeleteDocument("a", "work"),
                                       new IndexDocument("old", "a", "logins", null, null)), Guarantee.STORED);
            var newer = subject.index("new", "a", "work");
            subject.index("other", "a", "others").join();
            verify(searchClient, never()).bulkUpdate(any(), any());
            verify(searchClient).index(anyList(), any(), anyBoolean());
            creation.complete(null);
            newer.join();
        });
        InOrder order = inOrder(searchClient);
        order.verify(searchClient).index(anyList(), any(), anyBoolean());
        order.verify(searchClient).bulkUpdate(any(), any());
        order.verify(searchClient).index(anyList(), any(), anyBoolean());
    }

    @Test
    void auditTrailIsNotOvertakenIfTheWriteThatNeedsItIsRejected() {
        var creation = new CompletableFuture<Void>();
        when(searchClient.createAuditTrail(any())).thenReturn(creation);
        withProperties("""
                fluxzero.search.storage.logins=auditTrail
                fluxzero.search.retention.logins=P30D
                fluxzero.search.storage.invalid=unknown
                """, () -> {
            assertThrows(DocumentStoreException.class, () -> subject.bulkUpdate(
                    List.of(new IndexDocument("login", "a", "logins", null, null),
                            new IndexDocument("other", "a", "invalid", null, null)), Guarantee.STORED));
            var disabled = subject.setRetentionTime("logins", null);
            assertEquals(List.of(), sentRetentions());
            creation.complete(null);
            disabled.join();
        });
        assertEquals(List.of(retention("logins", null, Guarantee.STORED)), sentRetentions());
    }

    @Test
    void handledFailureOfAWaitingWriteDoesNotFailTheBatch() {
        var creation = new CompletableFuture<Void>();
        when(searchClient.createAuditTrail(any())).thenReturn(creation);
        when(searchClient.index(anyList(), any(), anyBoolean())).thenAnswer(
                i -> AsyncCompletionScope.register(CompletableFuture.failedFuture(new IllegalStateException("mock"))));
        subject.createAuditTrail("logins", null);
        assertDoesNotThrow(() -> AsyncCompletionScope.runAndAwait(() -> {
            var write = AsyncCompletionScope.takeOwnership(() -> subject.index("login", "a", "logins"));
            creation.complete(null);
            assertTrue(write.isCompletedExceptionally());
        }));
        assertThrows(Exception.class, () -> AsyncCompletionScope.runAndAwait(
                () -> subject.index("login", "a", "logins")));
    }

    @Test
    void handledFailureOfACollectionOperationDoesNotFailTheBatch() {
        var failure = new IllegalStateException("mock");
        when(searchClient.createAuditTrail(any())).thenAnswer(
                i -> AsyncCompletionScope.register(CompletableFuture.failedFuture(failure)));
        when(searchClient.deleteCollection(anyString(), any())).thenAnswer(
                i -> AsyncCompletionScope.register(CompletableFuture.failedFuture(failure)));
        for (Supplier<CompletableFuture<Void>> operation : List.<Supplier<CompletableFuture<Void>>>of(
                () -> subject.createAuditTrail("logins", null), () -> subject.deleteCollection("logins"))) {
            assertDoesNotThrow(() -> AsyncCompletionScope.runAndAwait(
                    () -> assertTrue(AsyncCompletionScope.takeOwnership(operation).isCompletedExceptionally())));
            assertThrows(Exception.class, () -> AsyncCompletionScope.runAndAwait(operation::get));
        }
    }

    @Test
    void otherOperationsDoNotOvertakeWritesThatWaitForTheAuditTrail() {
        var creation = new CompletableFuture<Void>();
        var done = CompletableFuture.<Void>completedFuture(null);
        when(searchClient.createAuditTrail(any())).thenReturn(creation);
        when(searchClient.delete(any(), any(), any())).thenReturn(done);
        when(searchClient.delete(any(), any(), anyInt())).thenReturn(done);
        when(searchClient.move(any(), any(), any(), any())).thenReturn(done);
        when(searchClient.move(any(), any(), any())).thenReturn(done);
        subject.createAuditTrail("logins", null);
        subject.index("login", "a", "logins");
        subject.deleteDocument("a", "logins");
        subject.bulkUpdate(List.of(new DeleteDocument("a", "logins")), Guarantee.STORED);
        subject.moveDocument("a", "logins", "archive");
        subject.search("logins").move("archive");
        subject.search("logins").delete();
        subject.setRetentionTime("logins", null);
        var last = subject.deleteCollection("logins");
        subject.deleteDocument("a", "others").join();
        verify(searchClient, never()).deleteCollection(any(), any());
        creation.complete(null);
        last.join();
        InOrder order = inOrder(searchClient);
        order.verify(searchClient).createAuditTrail(any());
        order.verify(searchClient).delete(any(), eq("others"), any());
        order.verify(searchClient).index(anyList(), any(), anyBoolean());
        order.verify(searchClient).delete(any(), eq("logins"), any());
        order.verify(searchClient).bulkUpdate(any(), any());
        order.verify(searchClient).move(any(), any(), any(), any());
        order.verify(searchClient).move(any(), any(), any());
        order.verify(searchClient).delete(any(), any(), anyInt());
        order.verify(searchClient).setCollectionRetention(any());
        order.verify(searchClient).deleteCollection(any(), any());
    }

    @Test
    void deletionStillFollowsAFailedAuditTrailWhichIsTriedAgainAfterwards() {
        var creation = new CompletableFuture<Void>();
        when(searchClient.createAuditTrail(any())).thenReturn(creation)
                .thenReturn(CompletableFuture.completedFuture(null));
        when(searchClient.delete(any(), any(), any())).thenReturn(CompletableFuture.completedFuture(null));
        withProperties("fluxzero.search.storage.logins=auditTrail", () -> {
            var write = subject.index("login", "a", "logins");
            var deletion = subject.deleteDocument("a", "logins");
            creation.completeExceptionally(new IllegalStateException("mock"));
            assertTrue(write.isCompletedExceptionally());
            deletion.join();
            subject.index("login", "a", "logins").join();
        });
        verify(searchClient, times(2)).createAuditTrail(any());
    }

    @Test
    void retentionCanBeDisabledRegardlessOfTheStorageProperty() {
        withProperties("fluxzero.search.storage.logins=unknown",
                       () -> subject.setRetentionTime("logins", null).join());
        assertEquals(List.of(retention("logins", null, Guarantee.STORED)), sentRetentions());
    }

    @Test
    void firstTypeInAListDeterminesTheRetention() {
        subject.index(List.of(new SharedWeek("a"), new SharedMonth("b")), "shared").join();
        assertEquals(List.of(retention("shared", Duration.ofDays(7), Guarantee.STORED)), sentRetentions());
    }

    @Test
    void serializedDocumentWithoutTypeIsStored() {
        var document = subject.getSerializer().toDocument("text", "a", "texts", now, now);
        subject.bulkUpdate(List.of(IndexDocument.fromDocument(document.withData(
                () -> document.getDocument().withType(null)))), Guarantee.STORED).join();
        verify(searchClient).bulkUpdate(any(), any());
    }

    @Test
    void failedWriteDoesNotFailTheOnesThatFollow() {
        var creation = new CompletableFuture<Void>();
        when(searchClient.createAuditTrail(any())).thenReturn(creation);
        when(searchClient.index(anyList(), any(), anyBoolean())).thenThrow(new IllegalStateException("mock"))
                .thenReturn(CompletableFuture.completedFuture(null));
        withProperties("fluxzero.search.storage.logins=auditTrail", () -> {
            var first = subject.index("login", "a", "logins");
            var second = subject.index("login", "b", "logins");
            creation.complete(null);
            assertTrue(first.isCompletedExceptionally());
            second.join();
        });
        verify(searchClient).createAuditTrail(any());
    }

    @Test
    void retentionOfAuditTrailCreatedInCodeIsKept() {
        when(searchClient.createAuditTrail(any())).thenReturn(CompletableFuture.completedFuture(null));
        withProperties("fluxzero.search.retention.logins=P7D", () -> {
            subject.createAuditTrail("logins", Duration.ofDays(3650)).join();
            subject.index("login", "a", "logins").join();
        });
        assertEquals(List.of(), sentRetentions());
    }

    @Test
    void propertyDoesNotReplaceAuditTrailCreatedInCode() {
        when(searchClient.createAuditTrail(any())).thenReturn(CompletableFuture.completedFuture(null));
        withProperties("fluxzero.search.storage.logins=auditTrail", () -> {
            subject.createAuditTrail("logins", Duration.ofDays(1)).join();
            subject.index("login", "a", "logins").join();
        });
        verify(searchClient).createAuditTrail(auditTrail("logins", 86400L));
    }

    @Test
    void auditTrailIsTriedAgainAfterAFailureAndCreatedAgainAfterDeletion() {
        when(searchClient.createAuditTrail(any()))
                .thenReturn(CompletableFuture.failedFuture(new IllegalStateException("mock")))
                .thenReturn(CompletableFuture.completedFuture(null));
        withProperties("fluxzero.search.storage.logins=auditTrail", () -> {
            assertTrue(subject.index("login", "a", "logins").isCompletedExceptionally());
            verify(searchClient, never()).index(anyList(), any(), anyBoolean());
            subject.index("login", "a", "logins").join();
            subject.deleteCollection("logins").join();
            subject.index("login", "a", "logins").join();
        });
        verify(searchClient, times(3)).createAuditTrail(any());
    }

    @Test
    void explicitRetentionIsKeptIfTheAuditTrailCouldNotBeCreated() {
        when(searchClient.createAuditTrail(any()))
                .thenReturn(CompletableFuture.failedFuture(new IllegalStateException("mock")))
                .thenReturn(CompletableFuture.completedFuture(null));
        withProperties("""
                fluxzero.search.storage.logins=auditTrail
                fluxzero.search.retention.logins=P1D
                """, () -> {
            assertTrue(subject.setRetentionTime("logins", Duration.ofDays(365)).isCompletedExceptionally());
            subject.index("login", "a", "logins").join();
        });
        verify(searchClient, times(2)).createAuditTrail(auditTrail("logins", Duration.ofDays(365).getSeconds()));
        assertEquals(List.of(), sentRetentions());
    }

    @Test
    void storagePropertyStillAppliesIfCreatingTheAuditTrailInCodeFails() {
        when(searchClient.createAuditTrail(any()))
                .thenReturn(CompletableFuture.failedFuture(new IllegalStateException("mock")))
                .thenReturn(CompletableFuture.completedFuture(null));
        withProperties("fluxzero.search.storage.logins=auditTrail", () -> {
            assertTrue(subject.createAuditTrail("logins", null).isCompletedExceptionally());
            subject.index("login", "a", "logins").join();
        });
        verify(searchClient, times(2)).createAuditTrail(any());
    }

    @Test
    void documentsNestedInStatefulHandlersAreOrdinaryDocuments() {
        when(searchClient.createAuditTrail(any())).thenReturn(CompletableFuture.completedFuture(null));
        withProperties("fluxzero.search.storage.steps=auditTrail",
                       () -> subject.index(new Process.Step("a"), "a", "steps").join());
        verify(searchClient).createAuditTrail(auditTrail("steps", Duration.ofDays(7).getSeconds()));
        assertEquals(List.of(retention("steps", Duration.ofDays(7), Guarantee.STORED)), sentRetentions());
    }

    @Test
    void stateOfAggregateIsKeptIfItsCollectionCannotBeResolved() {
        withProperties("fluxzero.search.retention.totals=P7D",
                       () -> ((DefaultDocumentStore) subject).sendDeclaredRetention(UnresolvedTotal.class, "totals"));
        assertEquals(List.of(), sentRetentions());
    }

    @Test
    void collectionsAreResolvedOutsideTheContextOfTheApplication() {
        withProperties("""
                totals.collection=prod-totals
                minutes.collection=prod-minutes
                fluxzero.search.retention.prod-totals=P7D
                fluxzero.search.storage.prod-totals=auditTrail
                """, () -> {
            subject.index(new ConfiguredTotal("a"), "a", "prod-totals").join();
            subject.index(new ConfiguredMinute("a"), "a", "prod-minutes").join();
        });
        verify(searchClient, never()).createAuditTrail(any());
        assertEquals(List.of(retention("prod-minutes", Duration.ofDays(7), Guarantee.STORED)), sentRetentions());
    }

    @Test
    void documentsThatAreUpdatedRemainInARegularCollection() {
        ((DefaultDocumentStore) subject).configureModelGraphSupport(
                mock(ModelRepository.class), () -> List.of(Draft.class));
        withProperties("""
                fluxzero.search.storage.drafts=auditTrail
                fluxzero.search.storage.handlers=auditTrail
                fluxzero.search.storage.states=auditTrail
                fluxzero.search.storage.Total=auditTrail
                """, () -> {
            subject.index("text", "a", "drafts").join();
            subject.index(new SearchableFirst("a"), "a", SearchableFirst.class).join();
            subject.index(new Total("a"), "a", Total.class).join();
            var serialized = subject.getSerializer().toDocument(new SearchableFirst("a"), "a", "states", now, now);
            subject.bulkUpdate(List.of(IndexDocument.fromDocument(serialized)), Guarantee.STORED).join();
        });
        verify(searchClient, never()).createAuditTrail(any());
        verify(searchClient, times(3)).index(anyList(), any(), anyBoolean());
        verify(searchClient).bulkUpdate(any(), any());
    }

    @Test
    void writesFailAsLongAsTheStoragePropertyIsInvalid() {
        withProperties("fluxzero.search.storage.logins=unknown", () -> {
            assertThrows(DocumentStoreException.class, () -> subject.index("login", "a", "logins"));
            assertThrows(DocumentStoreException.class, () -> subject.index("login", "a", "logins"));
        });
        verify(searchClient, never()).index(anyList(), any(), anyBoolean());
    }

    @Test
    void auditTrailCreatedInCodeFollowsTheConfiguredGuarantee() {
        when(searchClient.createAuditTrail(any())).thenReturn(CompletableFuture.completedFuture(null));
        withProperties("""
                fluxzero.search.storage.declared=auditTrail
                fluxzero.search.storage.both=auditTrail
                fluxzero.search.storage.invalid=audit-trail
                """, () -> {
            subject.createAuditTrail("standard", null).join();
            ((DefaultDocumentStore) subject).withDefaultGuarantee(Guarantee.SENT);
            subject.createAuditTrail("configured", null).join();
            subject.index("login", "a", "declared").join();
            subject.createAuditTrail("both", null).join();
            subject.createAuditTrail("invalid", null).join();
        });
        var captor = ArgumentCaptor.forClass(CreateAuditTrail.class);
        verify(searchClient, times(5)).createAuditTrail(captor.capture());
        assertEquals(List.of("standard STORED", "configured SENT", "declared STORED", "both STORED", "invalid STORED"),
                     captor.getAllValues().stream()
                             .map(request -> request.getCollection() + " " + request.getGuarantee()).toList());
    }

    @Test
    void auditTrailCreatedInCodeWithoutRetentionUsesTheProperty() {
        when(searchClient.createAuditTrail(any())).thenReturn(CompletableFuture.completedFuture(null));
        withProperties("fluxzero.search.retention.logins=P7D", () -> subject.createAuditTrail("logins", null).join());
        verify(searchClient).createAuditTrail(auditTrail("logins", Duration.ofDays(7).getSeconds()));
    }

    @Test
    void auditTrailCreatedAgainKeepsItsRetention() {
        when(searchClient.createAuditTrail(any())).thenReturn(CompletableFuture.completedFuture(null));
        withProperties("fluxzero.search.retention.logins=P7D", () -> {
            subject.index("login", "a", "logins").join();
            subject.createAuditTrail("logins", null).join();
            subject.setRetentionTime("logins", Duration.ofDays(90)).join();
            subject.createAuditTrail("logins", null).join();
            subject.setRetentionTime("logins", null).join();
            subject.createAuditTrail("logins", null).join();
        });
        InOrder order = inOrder(searchClient);
        order.verify(searchClient).createAuditTrail(auditTrail("logins", Duration.ofDays(7).getSeconds()));
        order.verify(searchClient).createAuditTrail(auditTrail("logins", Duration.ofDays(90).getSeconds()));
        order.verify(searchClient).createAuditTrail(auditTrail("logins", null));
    }

    @Test
    void allDocumentsOfAWriteAreChecked() {
        withProperties("""
                fluxzero.search.storage.Total=auditTrail
                fluxzero.search.retention.Total=P7D
                fluxzero.search.storage.handlers=auditTrail
                """, () -> {
            subject.bulkUpdate(List.of(new IndexDocument("text", "a", "Total", null, null),
                                       new IndexDocument(new Total("b"), "b", "Total", null, null)),
                               Guarantee.STORED).join();
            subject.index(List.of("text", new SearchableFirst("b")), "handlers").join();
        });
        verify(searchClient, never()).createAuditTrail(any());
        assertEquals(List.of(), sentRetentions());
    }

    @Test
    void declaredRetentionIsSentAgainWithoutAwaitingTheDeletion() {
        var deletion = new CompletableFuture<Void>();
        when(searchClient.deleteCollection(anyString(), any())).thenReturn(deletion);
        subject.index(new Minute("a", now), "a", "minutes").join();
        var deleted = subject.deleteCollection("minutes");
        subject.index(new Minute("b", now), "b", "minutes").join();
        assertEquals(2, sentRetentions().size());
        deletion.complete(null);
        deleted.join();
        subject.index(new Minute("c", now), "c", "minutes").join();
        assertEquals(2, sentRetentions().size());
    }

    @Test
    void writesDoNotDependOnTheFutureOfTheApplication() {
        var creation = new CompletableFuture<Void>();
        when(searchClient.createAuditTrail(any())).thenReturn(creation);
        subject.createAuditTrail("logins", null).cancel(true);
        var write = subject.index("login", "a", "logins");
        verify(searchClient, never()).index(anyList(), any(), anyBoolean());
        creation.complete(null);
        write.join();
    }

    private static CreateAuditTrail auditTrail(String collection, Long retention) {
        return argThat(request -> request.getCollection().equals(collection)
                                  && Objects.equals(request.getRetentionTimeInSeconds(), retention));
    }

    @SneakyThrows
    private void withProperties(String text, Runnable task) {
        Properties properties = new Properties();
        properties.load(new ByteArrayInputStream(text.getBytes(StandardCharsets.ISO_8859_1)));
        withProperties(properties::getProperty, task);
    }

    private void withProperties(PropertySource source, Runnable task) {
        ((DefaultDocumentStore) subject).withPropertySource(source);
        task.run();
    }

    @Test
    void localStoreRemovesExpiredDocuments() {
        assertExpiredDocumentsAreRemoved(TestFixture.create());
    }

    @Test
    void asyncFixtureRemovesExpiredDocuments() {
        assertExpiredDocumentsAreRemoved(TestFixture.createAsync());
    }

    private static void assertExpiredDocumentsAreRemoved(TestFixture fixture) {
        Instant expired = now.minus(Duration.ofDays(8)), boundary = now.minus(Duration.ofDays(7));
        fixture.atFixedTime(now)
                .givenDocument(new Minute("expired", expired), "expired", "history", expired)
                .givenDocument(new Minute("boundary", boundary), "boundary", "history", boundary)
                .givenDocument(new Minute("open", null), "open", "history", null)
                .whenExecuting(fc -> fc.documentStore().setRetentionTime("history", Duration.ofDays(7)).join())
                .expectThat(fc -> assertEquals(
                        List.of("boundary", "open"),
                        Fluxzero.search("history").fetchAll(Minute.class).stream().map(Minute::id).sorted().toList()));
    }

    /** Bypasses the checks of the document store, like an earlier version or another application would. */
    private static void setRetention(Fluxzero fluxzero, Class<?> type) {
        fluxzero.client().getSearchClient().setCollectionRetention(new SetCollectionRetention(
                fluxzero.documentStore().determineCollection(type), Duration.ofDays(7).getSeconds(), List.of("Task"),
                Guarantee.STORED)).join();
    }

    private List<SetCollectionRetention> sentRequests() {
        var captor = ArgumentCaptor.forClass(SetCollectionRetention.class);
        verify(searchClient, atLeast(0)).setCollectionRetention(captor.capture());
        return captor.getAllValues();
    }

    private List<Retention> sentRetentions() {
        return sentRequests().stream().map(r -> new Retention(
                r.getCollection(), r.getRetentionTimeInSeconds(), r.getGuarantee())).toList();
    }

    private static Retention retention(String collection, Duration time, Guarantee guarantee) {
        return new Retention(collection, time == null ? null : time.getSeconds(), guarantee);
    }

    private record Retention(String collection, Long seconds, Guarantee guarantee) {
    }

    @Searchable(collection = "minutes", timestampPath = "end", retention = "P7D")
    record Minute(@EntityId String id, Instant end) {
    }

    @Searchable(collection = "disabled", retention = "-")
    record Disabled(@EntityId String id) {
    }

    @Searchable(collection = "unspecified")
    record Unspecified(@EntityId String id) {
    }

    @Searchable(collection = "invalid", retention = "7 days")
    record Invalid(@EntityId String id) {
    }

    @Searchable(collection = "missing", retention = "${not.set}")
    record Missing(@EntityId String id) {
    }

    @Model(searchable = true, searchSettings = @SearchSettings(timestampPath = "end", retention = "P7D"))
    record Visit(@EntityId String id, Instant end) {
    }

    record CreateVisit(String id, Instant end) {
        @Apply
        Visit apply() {
            return new Visit(id, end);
        }
    }

    @Model(persistence = ModelPersistence.DOCUMENT, searchSettings = @SearchSettings(retention = "P7D"))
    record InvalidModel(@EntityId String id) {
    }

    @Model(searchable = true, persistence = ModelPersistence.DOCUMENT,
            searchSettings = @SearchSettings(timestampPath = "end", retention = "-"))
    record Former(@EntityId String id, Instant end) {
    }

    record CreateFormer(String id, Instant end) {
        @Apply
        Former apply() {
            return new Former(id, end);
        }
    }

    @Model(searchable = true, persistence = ModelPersistence.DOCUMENT,
            searchSettings = @SearchSettings(collection = "drafts", timestampPath = "end"))
    record Draft(@EntityId String id, Instant end) {
    }

    record CreateDraft(String id, Instant end) {
        @Apply
        Draft apply() {
            return new Draft(id, end);
        }
    }

    @Model(searchable = true, searchSettings = @SearchSettings(timestampPath = "end", retention = "${task.retention}"))
    record Configurable(@EntityId String id, Instant end) {
    }

    record CreateConfigurable(String id, Instant end) {
        @Apply
        Configurable apply() {
            return new Configurable(id, end);
        }
    }

    @Model(searchable = true, searchSettings = @SearchSettings(retention = "7 days"))
    record InvalidValue(@EntityId String id) {
    }

    @Searchable(collection = "handlers", retention = "P7D")
    @Stateful
    record SearchableFirst(@EntityId String id) {
    }

    @Stateful
    @Searchable(collection = "handlers", retention = "P7D")
    record StatefulFirst(@EntityId String id) {
    }

    @Searchable(collection = "shared", retention = "P7D")
    record SharedWeek(@EntityId String id) {
    }

    @Searchable(collection = "shared", retention = "P30D")
    record SharedMonth(@EntityId String id) {
    }

    @Stateful
    record Process(@EntityId String id) {
        @Searchable(collection = "steps", retention = "P7D")
        record Step(String id) {
        }
    }

    @Aggregate(eventSourced = false, searchable = true, collection = "${totals.collection:totals}")
    record ConfiguredTotal(@EntityId String id) {
    }

    @Searchable(collection = "${minutes.collection:minutes}", retention = "P7D")
    record ConfiguredMinute(@EntityId String id) {
    }

    @Aggregate(eventSourced = false, searchable = true, collection = "${missing}")
    record UnresolvedTotal(@EntityId String id) {
    }

    @Aggregate(eventSourced = false, searchable = true)
    record Total(@EntityId String id) {
    }

    @Model(searchable = true)
    record Task(@EntityId String id) {
    }

    @Model(searchable = true, persistence = ModelPersistence.DOCUMENT)
    record Settings(@EntityId String id) {
    }

    @Searchable(collection = "${not.set}")
    record Unresolved(String id) {
    }

    @Model(searchable = true, searchSettings = @SearchSettings(collection = "${not.set}"))
    record UnresolvedModel(@EntityId String id) {
    }

    @Searchable(collection = "optional", retention = "${optional.retention:}")
    record OptionalRetention(String id) {
    }

    @Searchable
    @java.lang.annotation.Retention(java.lang.annotation.RetentionPolicy.RUNTIME)
    @interface Temporary {
        String collection() default "temporary";

        String retention() default "P1D";
    }

    @Temporary(retention = "P2D")
    record Composed(String id) {
    }
}
