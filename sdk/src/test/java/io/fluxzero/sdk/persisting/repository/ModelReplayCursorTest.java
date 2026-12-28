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

package io.fluxzero.sdk.persisting.repository;

import io.fluxzero.common.Guarantee;
import io.fluxzero.common.api.Data;
import io.fluxzero.common.api.SerializedObject;
import io.fluxzero.common.api.Metadata;
import io.fluxzero.common.api.SerializedMessage;
import io.fluxzero.common.api.modeling.CommitModels;
import io.fluxzero.common.api.modeling.ModelCommitStep;
import io.fluxzero.common.api.modeling.ModelCommitTarget;
import io.fluxzero.common.api.modeling.ModelConflictPolicy;
import io.fluxzero.common.api.modeling.GetModelEvents;
import io.fluxzero.common.api.modeling.GetModelEventsResult;
import io.fluxzero.common.api.modeling.GetModelGraphResult;
import io.fluxzero.common.api.modeling.ModelEventMembership;
import io.fluxzero.common.api.modeling.ModelEventPayload;
import io.fluxzero.common.api.modeling.ModelEventStream;
import io.fluxzero.common.api.modeling.ModelHeadState;
import io.fluxzero.common.api.modeling.ModelReadBoundary;
import io.fluxzero.common.api.modeling.TrackModelUpdatesResult;
import io.fluxzero.common.caching.NoOpCache;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.common.Message;
import io.fluxzero.sdk.common.ThreadLocalContext;
import io.fluxzero.sdk.configuration.DefaultFluxzero;
import io.fluxzero.sdk.configuration.client.LocalClient;
import io.fluxzero.sdk.common.serialization.jackson.JacksonSerializer;
import io.fluxzero.sdk.modeling.CommitAttempt;
import io.fluxzero.sdk.modeling.SearchSettings;
import io.fluxzero.sdk.modeling.EntityHelper;
import io.fluxzero.sdk.modeling.Entity;
import io.fluxzero.sdk.modeling.EntityId;
import io.fluxzero.sdk.modeling.Graph;
import io.fluxzero.sdk.modeling.ImmutableModelRoot;
import io.fluxzero.sdk.modeling.Model;
import io.fluxzero.sdk.modeling.ModelPersistence;
import io.fluxzero.sdk.modeling.MutationPlan;
import io.fluxzero.sdk.persisting.caching.DefaultCache;
import io.fluxzero.sdk.persisting.eventsourcing.Apply;
import io.fluxzero.sdk.persisting.eventsourcing.EventSourcingException;
import io.fluxzero.sdk.persisting.eventsourcing.client.EventStoreClient;
import io.fluxzero.sdk.persisting.eventsourcing.client.LocalEventStoreClient;
import io.fluxzero.sdk.persisting.search.Searchable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class ModelReplayCursorTest {

    private static final ThreadLocal<String> replayContextMarker = ThreadLocalContext.create();

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void valueFirstAliasKeepsTheVerifiedRevisionWithoutPublishingAnotherCacheEntry(boolean changed) {
        EventStoreClient client = mock(EventStoreClient.class);
        ModelCacheTracker tracker = mock(ModelCacheTracker.class);
        var root = ImmutableModelRoot.<CachedReplayModel>builder().id("canonical").type(CachedReplayModel.class)
                .value(new CachedReplayModel("canonical")).sequenceNumber(changed ? 1L : 0L)
                .stateIndex(changed ? 11L : 10L).build();
        when(tracker.peekCurrentVersion("canonical", CachedReplayModel.class))
                .thenReturn(new ModelCacheTracker.CurrentModel(root, 20L, root.stateIndex(), 20L));
        var source = new ModelGraphResolver.HeadValue() {
            @Override public Class<?> type() { return CachedReplayModel.class; }
            @Override public ModelHeadState head() {
                return new ModelHeadState("canonical", CachedReplayModel.class.getSimpleName(), 0L, 10L, true, false);
            }
            @Override public Entity<?> get() { throw new AssertionError("Must retain value-first materialization"); }
        };
        var identity = new ModelGraphResolver.Identity("canonical", true, ModelReadBoundary.at(20L), false, source);
        var cursor = new ModelReplayCursor(client, mock(JacksonSerializer.class), mock(EntityHelper.class),
                new MutationPlan.Compiler(List.of()), NoOpCache.INSTANCE, null, null, null);
        if (changed) {
            assertThrows(EventSourcingException.class, () -> cursor.graphFallbackValue(identity, tracker, false));
        } else {
            assertSame(root, cursor.graphFallbackValue(identity, tracker, false).entity());
        }
        verifyNoInteractions(client);
        verify(tracker).peekCurrentVersion("canonical", CachedReplayModel.class);
        org.mockito.Mockito.verifyNoMoreInteractions(tracker);
    }

    @Test
    void graphReadAheadSharesTheMembershipBudgetAcrossTheActualBatch() {
        var budget = new ModelReplayCursor.GraphReadAhead(1_026);
        var target = new ModelHeadState("target", "child", 512, 10, true, false);
        var sibling = new ModelHeadState("sibling", "child", 512, 10, true, false);
        var small = new ModelHeadState("small", "child", 0, 10, true, false);

        budget.request(CachedReplayModel.class, target);
        assertTrue(budget.fits(sibling, target), "Two 513-event streams fit exactly");
        budget.reserve("sibling", sibling);
        assertFalse(budget.fits(small, target), "The outstanding sibling occupies the remaining budget");
        budget.consume("sibling", CachedReplayModel.class, sibling);
        assertTrue(budget.fits(small, target));
        assertFalse(budget.fits(sibling, small), "A short read cannot inherit the earlier stream length");
    }

    @Test
    void graphReadAheadBoundsCombinedHistoryEvenWhenIndividualSiblingsFit() {
        var budget = new ModelReplayCursor.GraphReadAhead(1_000);
        for (String id : List.of("one", "two", "three")) {
            budget.request(CachedReplayModel.class, new ModelHeadState(id, "child", 0, 10, true, false));
        }
        var target = new ModelHeadState("target", "child", 3, 10, true, false);
        var first = new ModelHeadState("first", "child", 7, 10, true, false);
        var second = new ModelHeadState("second", "child", 7, 10, true, false);

        assertTrue(budget.fits(first, target));
        assertTrue(budget.fits(second, target));
        budget.reserve("first", first);
        assertFalse(budget.fits(second, target), "Sixteen speculative events exceed twice the seven requested");
    }

    @Test
    void directReadDuringReplayConsumesTheReservationOnlyOnce() {
        var budget = new ModelReplayCursor.GraphReadAhead(100);
        var head = new ModelHeadState("pending", "child", 1, 10, true, false);
        budget.request(CachedReplayModel.class, new ModelHeadState("first", "child", 1, 10, true, false));
        assertEquals(1, budget.slotsForNextRead());
        budget.reserve("pending", head);

        // The direct read wins the race with publication of the speculative result.
        assertNull(budget.consume("pending", CachedReplayModel.class, head));
        assertEquals(2, budget.slotsForNextRead());
        budget.loaded("pending", mock(Entity.class));
        assertNull(budget.consume("pending", CachedReplayModel.class, head));
        assertEquals(2, budget.slotsForNextRead());
    }

    @Test
    void blankFunctionalIdDoesNotAddAnInvalidProbeToAValidDecoratedRead() {
        LocalEventStoreClient client = mock(LocalEventStoreClient.class);
        when(client.getModelEvents(any())).thenAnswer(invocation -> {
            GetModelEvents request = invocation.getArgument(0);
            assertEquals(1, request.getRequests().size());
            assertEquals("prefix-", request.getRequests().getFirst().getModelId());
            return new GetModelEventsResult(request.getRequestId(), 42L, List.of(),
                    List.of(new ModelEventStream("prefix-", null, List.of())));
        });
        ModelReplayCursor cursor = new ModelReplayCursor(client, mock(JacksonSerializer.class), mock(EntityHelper.class),
                new MutationPlan.Compiler(List.of()), NoOpCache.INSTANCE, null, null, null);
        var target = new MutationPlan.ResolvedModel("prefix-", CachedReplayModel.class,
                MutationPlan.Access.READ_ONLY, List.of("id"));
        var loaded = cursor.contextWithHeadProbe(new MutationPlan.Resolution(List.of(target), List.of()),
                ModelReadBoundary.current(), null, false, new ModelReplayCursor.HeadProbe(""));
        assertEquals(42L, loaded.readStateIndex());
        verify(client, times(1)).getModelEvents(any());
    }

    @ParameterizedTest
    @ValueSource(strings = {"valid", "wrong-id", "unexpected-membership", "missing-stream", "future-head"})
    void fallbackHeadProbeValidatesMetadataWithoutReplayingForeignHistory(String mode) {
        LocalEventStoreClient client = mock(LocalEventStoreClient.class);
        JacksonSerializer serializer = mock(JacksonSerializer.class);
        ModelTypeResolver types = mock(ModelTypeResolver.class);
        when(types.knownModelType("foreign", "raw")).thenReturn(java.util.Optional.empty());
        when(client.getModelEvents(any())).thenAnswer(invocation -> {
            GetModelEvents request = invocation.getArgument(0);
            assertEquals(2, request.getRequests().size());
            assertEquals(0, request.getRequests().getLast().getMaxSize());
            var streams = new ArrayList<ModelEventStream>();
            streams.add(new ModelEventStream("prefixed-raw", null, List.of()));
            if (!mode.equals("missing-stream")) {
                streams.add(new ModelEventStream(mode.equals("wrong-id") ? "wrong" : "raw",
                        new ModelHeadState("raw", "foreign", -1L,
                                mode.equals("future-head") ? 43L : 40L, false, false),
                        mode.equals("unexpected-membership") ? java.util.Collections.singletonList(null) : List.of()));
            }
            return new GetModelEventsResult(request.getRequestId(), 42L, List.of(), streams);
        });
        ModelReplayCursor cursor = new ModelReplayCursor(client, serializer, mock(EntityHelper.class),
                new MutationPlan.Compiler(List.of()), NoOpCache.INSTANCE, null, null, null,
                ModelReplayCursor.EventBoundaryBarrier.NONE, types);
        var target = new MutationPlan.ResolvedModel("prefixed-raw", CachedReplayModel.class,
                MutationPlan.Access.READ_ONLY, List.of("id"));
        var probe = new ModelReplayCursor.HeadProbe("raw");
        Runnable load = () -> cursor.contextWithHeadProbe(new MutationPlan.Resolution(List.of(target), List.of()),
                ModelReadBoundary.current(), null, false, probe);
        if (mode.equals("valid")) {
            load.run();
            assertNull(cursor.graphFallbackIdentity("raw", CachedReplayModel.class, ModelReadBoundary.at(42L),
                                                    false, null, probe));
        } else {
            assertThrows(EventSourcingException.class, load::run);
        }
        verify(client, times(1)).getModelEvents(any());
        verifyNoInteractions(serializer);
    }

    @ParameterizedTest
    @ValueSource(strings = {"valid", "newer-value", "empty-alias"})
    void currentSingletonRequiresCoherentCacheEvidence(String mode) {
        EventStoreClient client = mock(EventStoreClient.class);
        ModelCacheTracker tracker = mock(ModelCacheTracker.class);
        var root = ImmutableModelRoot.<AliasedCacheModel>builder().id("cached").type(AliasedCacheModel.class)
                .value(mode.equals("empty-alias") ? null : new AliasedCacheModel("cached", "friendly"))
                .stateIndex(mode.equals("newer-value") ? 31L : 10L).sequenceNumber(0L).build();
        when(tracker.currentVersion("cached", AliasedCacheModel.class))
                .thenReturn(new ModelCacheTracker.CurrentModel(root, 30L, root.stateIndex(), 30L));
        when(client.getModelEvents(any())).thenAnswer(invocation -> {
            GetModelEvents request = invocation.getArgument(0);
            return new GetModelEventsResult(request.getRequestId(), 42L, List.of(),
                    List.of(new ModelEventStream("cached", null, List.of())));
        });
        ModelReplayCursor cursor = new ModelReplayCursor(client, mock(JacksonSerializer.class),
                mock(EntityHelper.class), new MutationPlan.Compiler(List.of()), NoOpCache.INSTANCE, null, null, null);
        var target = new MutationPlan.ResolvedModel("cached", AliasedCacheModel.class,
                MutationPlan.Access.READ_ONLY, List.of("id"));
        var loaded = cursor.contextWithHeadProbe(new MutationPlan.Resolution(List.of(target), List.of()),
                ModelReadBoundary.current(), tracker, false, null);
        if (mode.equals("valid")) {
            assertSame(root, loaded.entity("cached"));
            assertEquals(30L, loaded.readStateIndex());
            verifyNoInteractions(client);
        } else {
            assertTrue(loaded.entity("cached").isEmpty());
            assertEquals(42L, loaded.readStateIndex());
            verify(client).getModelEvents(any());
        }
    }

    @Model(searchable = false)
    record AliasedCacheModel(@EntityId String id, @io.fluxzero.sdk.modeling.Alias String alias) {}

    @ParameterizedTest
    @ValueSource(longs = {10L, 20L, 30L})
    void pinnedCurrentGraphReusesCanonicalCacheProofWithoutHeadRead(long boundary) {
        EventStoreClient client = mock(EventStoreClient.class);
        ModelCacheTracker tracker = mock(ModelCacheTracker.class);
        var root = ImmutableModelRoot.<CachedReplayModel>builder().id("cached").type(CachedReplayModel.class)
                .value(new CachedReplayModel("cached")).stateIndex(10L).sequenceNumber(0L).build();
        when(tracker.peekCurrentVersion("cached", CachedReplayModel.class))
                .thenReturn(new ModelCacheTracker.CurrentModel(root, 30L, 10L, 30L));
        ModelReplayCursor cursor = new ModelReplayCursor(client, mock(JacksonSerializer.class),
                mock(EntityHelper.class), new MutationPlan.Compiler(List.of()), NoOpCache.INSTANCE, null, null, null);

        var identity = cursor.graphIdentity("cached", CachedReplayModel.class,
                ModelReadBoundary.state(boundary, true), false, tracker);

        assertEquals("cached", identity.modelId());
        assertTrue(identity.present());
        assertEquals(boundary, identity.boundary().stateIndex());
        assertSame(root, identity.entity().get());
        var value = cursor.graphValue("cached", CachedReplayModel.class,
                ModelReadBoundary.state(boundary, true), tracker, false);
        assertEquals(boundary, value.boundary().stateIndex());
        assertSame(root, value.entity());
        verifyNoInteractions(client);
    }

    @ParameterizedTest
    @ValueSource(strings = {"older-proof", "newer-value", "alias", "missing", "no-proof",
                           "current", "historical", "before", "commit", "event"})
    void graphIdentityDoesNotSubstituteAnUnprovedCacheBoundary(String mode) {
        EventStoreClient client = mock(EventStoreClient.class);
        ModelCacheTracker tracker = mock(ModelCacheTracker.class);
        var root = ImmutableModelRoot.<CachedReplayModel>builder()
                .id(mode.equals("alias") ? "owner" : "cached").type(CachedReplayModel.class)
                .value(mode.equals("missing") ? null : new CachedReplayModel("cached"))
                .stateIndex(mode.equals("newer-value") ? 21L : 10L).sequenceNumber(0L).build();
        when(tracker.peekCurrentVersion("cached", CachedReplayModel.class)).thenReturn(mode.equals("no-proof") ? null
                : new ModelCacheTracker.CurrentModel(root, mode.equals("older-proof") ? 19L : 30L, root.stateIndex(), 30L));
        when(client.getModelEvents(any())).thenAnswer(invocation -> {
            GetModelEvents request = invocation.getArgument(0);
            return new GetModelEventsResult(request.getRequestId(), 20L, List.of(),
                    List.of(new ModelEventStream("cached", null, List.of())));
        });
        ModelReplayCursor cursor = new ModelReplayCursor(client, mock(JacksonSerializer.class),
                mock(EntityHelper.class), new MutationPlan.Compiler(List.of()), NoOpCache.INSTANCE, null, null, null);
        ModelReadBoundary boundary = switch (mode) {
            case "current" -> ModelReadBoundary.current();
            case "before" -> ModelReadBoundary.at(20L).asBefore();
            case "commit" -> ModelReadBoundary.commit("commit", 0).resolved(20L);
            case "event" -> ModelReadBoundary.event(1L).resolved(20L);
            default -> ModelReadBoundary.state(20L, true);
        };

        var identity = cursor.graphIdentity("cached", CachedReplayModel.class, boundary,
                mode.equals("historical"), tracker);

        assertFalse(identity.present());
        verify(client).getModelEvents(any());

        var value = cursor.graphValue("cached", CachedReplayModel.class, boundary,
                tracker, mode.equals("historical"));
        assertTrue(value.entity().isEmpty());
        verify(client, times(2)).getModelEvents(any());
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 64, 129})
    void unchangedCachedSuffixPinsFreshBoundaryWithoutReplay(int count) {
        LocalEventStoreClient client = mock(LocalEventStoreClient.class);
        JacksonSerializer serializer = mock(JacksonSerializer.class);
        EntityHelper helper = mock(EntityHelper.class);
        List<GetModelEvents> requests = new ArrayList<>();
        when(client.getModelEvents(any())).thenAnswer(invocation -> {
            GetModelEvents request = invocation.getArgument(0);
            requests.add(request);
            assertTrue(request.getBoundary().stateIndex() == null || request.getBoundary().stateIndex() == 42L);
            return new GetModelEventsResult(request.getRequestId(), 42L, List.of(),
                    request.getRequests().stream().map(stream -> {
                        assertEquals(0L, stream.getLastSequenceNumber());
                        return new ModelEventStream(stream.getModelId(), new ModelHeadState(stream.getModelId(),
                                CachedReplayModel.class.getSimpleName(), 0L, 0L, true, false), List.of());
                    }).toList());
        });
        try (DefaultCache cache = new DefaultCache()) {
            var targets = IntStream.range(0, count).mapToObj(i -> new MutationPlan.ResolvedModel(
                    "cached-" + i, CachedReplayModel.class, MutationPlan.Access.READ_ONLY, List.of("id"))).toList();
            for (var target : targets) {
                cache.put(target.modelId(), ImmutableModelRoot.<CachedReplayModel>builder()
                        .id(target.modelId()).type(CachedReplayModel.class)
                        .value(new CachedReplayModel(target.modelId())).stateIndex(0L).sequenceNumber(0L).build());
            }
            ModelReplayCursor cursor = new ModelReplayCursor(client, serializer, helper,
                    new MutationPlan.Compiler(List.of()), cache, null, null, null);

            var loaded = cursor.session().reconstruct(targets, ModelReadBoundary.current());

            assertEquals(42L, loaded.stateIndex());
            assertEquals(count, loaded.entities().size());
            for (var target : targets) {
                assertSame(cache.get(target.modelId()), loaded.entities().get(target.modelId()));
            }
            assertEquals(1, requests.size());
            verifyNoInteractions(serializer, helper);
        }
    }

    @Test
    void cachedCurrentGraphDoesNotInventCompleteHistoricalDocumentHistory() {
        String id = "mixed";
        var root = ImmutableModelRoot.<CachedMixedModel>builder().id(id).type(CachedMixedModel.class)
                .value(new CachedMixedModel(id)).stateIndex(10L).sequenceNumber(1L).build();
        ModelCacheTracker tracker = mock(ModelCacheTracker.class);
        ModelCache cache = new ModelCache(new DefaultCache());
        cache.put(id, root);
        when(tracker.peekCurrentVersion(id, CachedMixedModel.class))
                .thenReturn(new ModelCacheTracker.CurrentModel(root, 30L, 10L, 30L));
        EventStoreClient client = mock(EventStoreClient.class);
        when(client.getModelEvents(any())).thenAnswer(invocation -> {
            GetModelEvents request = invocation.getArgument(0);
            return new GetModelEventsResult(request.getRequestId(), 20L, List.of(), List.of(new ModelEventStream(
                    id, new ModelHeadState(id, CachedMixedModel.class.getSimpleName(), 1L, 10L, false, false), List.of())));
        });
        ModelTypeResolver types = new ModelTypeResolver() {
            @Override public String modelName(Class<?> type) { return type.getSimpleName(); }
            @Override public Class<?> modelType(String name, String modelId) { return CachedMixedModel.class; }
        };
        ModelReplayCursor cursor = new ModelReplayCursor(client, new JacksonSerializer(), mock(EntityHelper.class),
                new MutationPlan.Compiler(List.of()), cache, null, null, null,
                ModelReplayCursor.EventBoundaryBarrier.NONE, types);
        var boundary = ModelReadBoundary.at(20L);

        assertSame(root, cursor.graphValue(id, CachedMixedModel.class, boundary, tracker, false).entity());
        assertSame(root, cursor.graphIdentity(id, CachedMixedModel.class, boundary, false, tracker).entity().get());
        verifyNoInteractions(client);
        assertThrows(EventSourcingException.class,
                () -> cursor.graphValue(id, CachedMixedModel.class, boundary, tracker, true));
        assertThrows(EventSourcingException.class,
                () -> cursor.graphIdentity(id, CachedMixedModel.class, boundary, true, tracker).entity().get());
    }

    @ParameterizedTest
    @ValueSource(strings = {"state", "commit", "event"})
    void historicalHeadProvesAnExactCachedRevisionWithoutCurrentTrackerCoverage(String selector) {
        String id = "cached";
        var root = ImmutableModelRoot.<CachedReplayModel>builder().id(id).type(CachedReplayModel.class)
                .value(new CachedReplayModel(id)).stateIndex(10L).sequenceNumber(0L).build();
        try (DefaultCache delegate = new DefaultCache()) {
            ModelCache cache = new ModelCache(delegate);
            cache.put(id, root);
            EventStoreClient client = mock(EventStoreClient.class);
            var head = new ModelHeadState(id, CachedReplayModel.class.getSimpleName(), 0L, 10L, true, false);
            ModelReadBoundary boundary = switch (selector) {
                case "commit" -> ModelReadBoundary.commit("commit", 0);
                case "event" -> ModelReadBoundary.event(1L);
                default -> ModelReadBoundary.at(20L);
            };
            when(client.getModelEvents(any())).thenAnswer(invocation -> {
                GetModelEvents request = invocation.getArgument(0);
                assertEquals(boundary, request.getBoundary());
                assertEquals(0, request.getRequests().getFirst().getMaxSize());
                return new GetModelEventsResult(request.getRequestId(), 20L, List.of(),
                        List.of(new ModelEventStream(id, head, List.of())));
            });
            ModelTypeResolver types = mock(ModelTypeResolver.class);
            when(types.modelType(head.getModelType(), id)).thenAnswer(ignored -> CachedReplayModel.class);
            when(types.modelName(CachedReplayModel.class)).thenReturn(head.getModelType());
            JacksonSerializer serializer = mock(JacksonSerializer.class);
            EntityHelper helper = mock(EntityHelper.class);
            var cursor = new ModelReplayCursor(client, serializer, helper, new MutationPlan.Compiler(List.of()),
                    cache, null, null, null, ModelReplayCursor.EventBoundaryBarrier.NONE, types);

            var identity = cursor.graphIdentity(id, CachedReplayModel.class, boundary, true, null);

            assertEquals(20L, identity.boundary().stateIndex());
            assertTrue(identity.historical());
            assertSame(root, identity.entity().get());
            verify(client).getModelEvents(any());

            var next = root.toBuilder().sequenceNumber(1L).stateIndex(30L).previous(root).build();
            cache.put(id, next.toBuilder().sequenceNumber(2L).stateIndex(40L).previous(next).build());
            var retained = cursor.graphIdentity(id, CachedReplayModel.class, boundary, true, null);
            assertEquals(20L, retained.boundary().stateIndex());
            assertSame(root, retained.entity().get());
            var target = new MutationPlan.ResolvedModel(id, CachedReplayModel.class,
                    MutationPlan.Access.READ_ONLY, List.of("id"));
            var batch = cursor.session().reconstruct(List.of(target), boundary);
            assertEquals(20L, batch.stateIndex());
            assertSame(root, batch.entities().get(id));
            assertTrue(batch.cachePublications().isEmpty());
            verifyNoInteractions(serializer, helper);
        }
    }

    @Test
    void documentOnlyGraphDoesNotReuseAnEventSourcedCacheProof() {
        String id = "document";
        var head = directDocumentHead(id, 1L, 10L);
        var root = ImmutableModelRoot.<CurrentDocument>builder().id(id).type(CurrentDocument.class)
                .value(new CurrentDocument(id, "current")).stateIndex(10L).sequenceNumber(1L).build();
        ModelCacheTracker tracker = mock(ModelCacheTracker.class);
        ModelReplayCursor.DocumentReader documents = mock(ModelReplayCursor.DocumentReader.class);
        when(documents.load(id, CurrentDocument.class, false))
                .thenReturn(new ModelReplayCursor.DocumentVersion(root, head));
        EventStoreClient client = mock(EventStoreClient.class);
        when(client.getModelEvents(any())).thenAnswer(invocation -> {
            GetModelEvents request = invocation.getArgument(0);
            return new GetModelEventsResult(request.getRequestId(), 20L, List.of(),
                    List.of(new ModelEventStream(id, head, List.of())));
        });
        ModelReplayCursor cursor = new ModelReplayCursor(client, new JacksonSerializer(), mock(EntityHelper.class),
                new MutationPlan.Compiler(List.of()), NoOpCache.INSTANCE, null, documents, null,
                ModelReplayCursor.EventBoundaryBarrier.NONE, currentDocumentTypes());

        assertEquals(root.get(), cursor.graphValue(id, CurrentDocument.class, ModelReadBoundary.at(20L),
                                                   tracker, false).entity().get());
        verify(client).getModelEvents(any());
        verify(documents).load(id, CurrentDocument.class, false);
        verifyNoInteractions(tracker);
    }

    @Model(searchable = true, persistence = {ModelPersistence.EVENT_SOURCED, ModelPersistence.DOCUMENT})
    private record CachedMixedModel(@EntityId String id) {}

    @ParameterizedTest
    @ValueSource(strings = {"incomplete", "deleted", "future", "behind", "wrong-stream", "wrong-boundary"})
    void emptyCachedSuffixStillRejectsInvalidStorageEvidence(String mode) {
        LocalEventStoreClient client = mock(LocalEventStoreClient.class);
        when(client.getModelEvents(any())).thenAnswer(invocation -> {
            GetModelEvents request = invocation.getArgument(0);
            var head = new ModelHeadState("cached", CachedReplayModel.class.getSimpleName(),
                    mode.equals("behind") ? -1L : 0L, mode.equals("future") ? 43L : 0L,
                    !mode.equals("incomplete"), mode.equals("deleted"));
            return new GetModelEventsResult(request.getRequestId(), mode.equals("wrong-boundary") ? 41L : 42L,
                    List.of(), List.of(new ModelEventStream(mode.equals("wrong-stream") ? "other" : "cached",
                                                            head, List.of())));
        });
        try (DefaultCache cache = new DefaultCache()) {
            var original = ImmutableModelRoot.<CachedReplayModel>builder().id("cached").type(CachedReplayModel.class)
                    .value(new CachedReplayModel("cached")).stateIndex(0L).sequenceNumber(0L).build();
            cache.put("cached", original);
            ModelReplayCursor cursor = new ModelReplayCursor(client, mock(JacksonSerializer.class),
                    mock(EntityHelper.class), new MutationPlan.Compiler(List.of()), cache, null, null, null);

            assertThrows(EventSourcingException.class, () -> cursor.session().reconstruct(List.of(
                    new MutationPlan.ResolvedModel("cached", CachedReplayModel.class,
                                                  MutationPlan.Access.READ_ONLY, List.of("id"))),
                    ModelReadBoundary.state(42L, false)));
            assertSame(original, cache.get("cached"));
        }
    }

    /** Older Runtimes reset the deletion of a head when an event without a change moves it. */
    @ParameterizedTest
    @ValueSource(longs = {-1L, 1L})
    void aHeadThatLostItsDeletionStillGivesADeletedModel(long sequenceNumber) {
        LocalEventStoreClient client = mock(LocalEventStoreClient.class);
        when(client.getModelEvents(any())).thenAnswer(invocation -> new GetModelEventsResult(
                invocation.<GetModelEvents>getArgument(0).getRequestId(), 42L, List.of(),
                List.of(new ModelEventStream("cached", new ModelHeadState(
                        "cached", CachedReplayModel.class.getSimpleName(), sequenceNumber, 5L, true, false), List.of()))));
        try (DefaultCache cache = new DefaultCache()) {
            if (sequenceNumber >= 0L) {
                cache.put("cached", ImmutableModelRoot.<CachedReplayModel>builder().id("cached")
                        .type(CachedReplayModel.class).stateIndex(0L).sequenceNumber(sequenceNumber).build());
            }
            ModelReplayCursor cursor = new ModelReplayCursor(client, mock(JacksonSerializer.class),
                    mock(EntityHelper.class), new MutationPlan.Compiler(List.of()), cache, null, null, null);
            var target = new MutationPlan.ResolvedModel(
                    "cached", CachedReplayModel.class, MutationPlan.Access.READ_ONLY, List.of("id"));

            // The second read continues from the first one, which is at the position of the head.
            for (int read = 0; read < 2; read++) {
                assertTrue(cursor.session().reconstruct(List.of(target), ModelReadBoundary.state(42L, false))
                                   .entities().get("cached").isEmpty());
            }
        }
    }

    /** Older Runtimes move a head for an event without a change, so the Model was the same before that event. */
    @Test
    void theStateBeforeAnEventThatOnlyMovedTheHeadIsKept() {
        LocalEventStoreClient client = mock(LocalEventStoreClient.class);
        JacksonSerializer serializer = new JacksonSerializer();
        when(client.getModelEvents(any())).thenAnswer(invocation -> {
            GetModelEvents request = invocation.getArgument(0);
            boolean moved = request.getBoundary().stateIndex() >= 5L;
            boolean read = request.getRequests().getFirst().getLastSequenceNumber() >= 0L;
            return new GetModelEventsResult(request.getRequestId(), moved ? 5L : 4L,
                    read ? List.of() : List.of(new ModelEventPayload(1, new Message(new CachedCreated("cached")).serialize(serializer))),
                    List.of(new ModelEventStream("cached", new ModelHeadState(
                            "cached", CachedReplayModel.class.getSimpleName(), 0L, moved ? 5L : 1L, true, false),
                            read ? List.of() : List.of(new ModelEventMembership(0L, 1L, 0L, "create", 0, null)))));
        });
        ModelReplayCursor cursor = new ModelReplayCursor(client, serializer, mock(EntityHelper.class),
                new MutationPlan.Compiler(List.of()), NoOpCache.INSTANCE, null, null, null);

        assertEquals(new CachedReplayModel("cached"), cursor.graphValue(
                "cached", CachedReplayModel.class, ModelReadBoundary.at(5L).asBefore(), null, true).entity().get());
    }

    @Test
    void suffixPagingDoesNotMutateCallerCursorsOrPublishedHeads() {
        LocalEventStoreClient client = mock(LocalEventStoreClient.class);
        ModelHeadState head = new ModelHeadState("a", "example.A", 1L, 1L, true, false);
        when(client.getModelEvents(any())).thenAnswer(invocation -> {
            GetModelEvents request = invocation.getArgument(0);
            assertThrows(UnsupportedOperationException.class, () -> request.getRequests().clear());
            return pageResponse(request, head);
        });
        ModelReplayCursor cursor = new ModelReplayCursor(client, new ModelReplayCursor.Settings(4, 1, 1, 16L));
        Map<String, Long> input = new LinkedHashMap<>(Map.of("a", -1L));
        var result = cursor.load(input, ModelReadBoundary.current(), ignored -> assertEquals(Map.of("a", -1L), input));

        assertEquals(Map.of("a", -1L), input);
        assertEquals(Map.of("a", head), result.heads());
        assertThrows(UnsupportedOperationException.class, () -> result.heads().clear());
        verify(client, times(2)).getModelEvents(any());
    }

    @ParameterizedTest
    @ValueSource(ints = {2, 64})
    void mixedCachedAndNewStreamsOnlyReplayNewMemberships(int count) {
        LocalEventStoreClient client = mock(LocalEventStoreClient.class);
        JacksonSerializer serializer = new JacksonSerializer();
        when(client.getModelEvents(any())).thenAnswer(invocation -> {
            GetModelEvents request = invocation.getArgument(0);
            assertEquals(0L, request.getRequests().getFirst().getLastSequenceNumber());
            assertEquals(-1L, request.getRequests().getLast().getLastSequenceNumber());
            List<ModelEventPayload> payloads = new ArrayList<>();
            List<ModelEventStream> streams = new ArrayList<>();
            streams.add(new ModelEventStream("cached", new ModelHeadState("cached",
                    CachedReplayModel.class.getSimpleName(), 0L, 0L, true, false), List.of()));
            for (int i = 1; i < count; i++) {
                String id = "new-" + i;
                payloads.add(new ModelEventPayload(i, new Message(new CachedCreated(id)).serialize(serializer)));
                streams.add(new ModelEventStream(id, new ModelHeadState(id,
                        CachedReplayModel.class.getSimpleName(), 0L, i, true, false),
                        List.of(new ModelEventMembership(0L, i, i - 1L, "create-" + i, 0, null))));
            }
            return new GetModelEventsResult(request.getRequestId(), 128L, payloads, streams);
        });
        try (DefaultCache cache = new DefaultCache()) {
            var original = ImmutableModelRoot.<CachedReplayModel>builder().id("cached").type(CachedReplayModel.class)
                    .value(new CachedReplayModel("cached")).stateIndex(0L).sequenceNumber(0L).build();
            cache.put("cached", original);
            ModelReplayCursor cursor = new ModelReplayCursor(client, serializer, mock(EntityHelper.class),
                    new MutationPlan.Compiler(List.of()), cache, null, null, null);
            AtomicInteger replayed = new AtomicInteger();
            cursor.configureReplayRestoration(message -> { replayed.incrementAndGet(); return message; });
            var targets = IntStream.range(0, count).mapToObj(i -> new MutationPlan.ResolvedModel(
                    i == 0 ? "cached" : "new-" + i, CachedReplayModel.class,
                    MutationPlan.Access.READ_ONLY, List.of("id"))).toList();

            var loaded = cursor.session().reconstruct(targets, ModelReadBoundary.current());

            assertEquals(128L, loaded.stateIndex());
            assertSame(original, loaded.entities().get("cached"));
            for (int i = 1; i < count; i++) {
                assertEquals(new CachedReplayModel("new-" + i), loaded.entities().get("new-" + i).get());
            }
            assertEquals(count - 1, replayed.get());
            verify(client).getModelEvents(any());
        }
    }

    @Test
    void parallelReplayPreservesApplicationAndParticipatingContext() {
        verifyParallelReplayContext(false);
    }

    @Test
    void parallelReplayCorrectsContextChangedByAnEarlierModelInTheSameChunk() {
        verifyParallelReplayContext(true);
    }

    private void verifyParallelReplayContext(boolean changeContext) {
        AtomicReference<Fluxzero> expectedApplication = new AtomicReference<>();
        AtomicInteger inspectedPayloads = new AtomicInteger();
        JacksonSerializer serializer = new JacksonSerializer() {
            @Override
            public Class<?> serializedClassWithoutUpcasting(SerializedObject<?> serializedObject) {
                if (ReplayContextCreated.class.getName().equals(serializedObject.getType())) {
                    assertSame(expectedApplication.get(), Fluxzero.get());
                    assertEquals("replay-context", replayContextMarker.get());
                    inspectedPayloads.incrementAndGet();
                }
                return super.serializedClassWithoutUpcasting(serializedObject);
            }
        };
        Instant now = Instant.parse("2026-09-05T12:00:00Z");
        try (Fluxzero application = DefaultFluxzero.builder()
                .disableKeepalive().disableShutdownHook()
                .replaceSerializer(serializer).build(LocalClient.newInstance(null))) {
            expectedApplication.set(application);
            application.withClock(Clock.fixed(now, ZoneOffset.UTC));
            List<String> ids = IntStream.range(0, 64).mapToObj(index -> "context-" + index).toList();
            List<ModelCommitStep> steps = ids.stream().map(id -> ModelCommitStep.builder()
                    .event(new Message(new ReplayContextCreated(id, changeContext)).serialize(serializer))
                    .targets(List.of(ModelCommitTarget.builder()
                                             .modelId(id).modelType(ReplayContextModel.class.getSimpleName())
                                             .storeEvent(true).updateState(true).relationships(List.of()).build()))
                    .build()).toList();
            application.client().getEventStoreClient().commitModels(new CommitModels(
                    "replay-context", -1L, ids, steps, ModelConflictPolicy.ACCEPT,
                    Guarantee.STORED, true)).join();
            replayContextMarker.set("replay-context");
            Runnable replay = () -> application.execute(current -> {
                // The smaller load is a control for the existing sequential path.
                for (int size : changeContext ? List.of(64) : List.of(31, 64)) {
                    var loaded = current.modelRepository().loadAll(ids.subList(0, size), ReplayContextModel.class);
                    assertEquals(size, loaded.size());
                    for (var model : loaded) {
                        assertEquals(now, model.get().timestamp());
                        assertEquals("replay-context", model.get().context());
                    }
                    assertSame(application, Fluxzero.get());
                    assertEquals("replay-context", replayContextMarker.get());
                }
            });
            if (changeContext) {
                // Guarantee multiple models per chunk independently of the test machine's processor count.
                try (ForkJoinPool pool = new ForkJoinPool(2)) {
                    pool.submit(ThreadLocalContext.capture().wrap(replay)).join();
                }
            } else {
                replay.run();
            }
            assertTrue(inspectedPayloads.get() >= (changeContext ? 64 : 95));
        } finally {
            replayContextMarker.remove();
        }
    }

    @Test
    void directReplayWithHistoricalFallbackKeepsSessionViewsSequential() {
        JacksonSerializer serializer = new JacksonSerializer();
        List<String> ids = IntStream.range(0, 64).mapToObj(index -> "historical-" + index).toList();
        AtomicInteger historicalReads = new AtomicInteger();
        EventStoreClient client = mock(EventStoreClient.class);
        when(client.getModelEvents(any())).thenAnswer(invocation -> {
            GetModelEvents request = invocation.getArgument(0);
            if (Long.valueOf(-1L).equals(request.getBoundary().stateIndex())) {
                historicalReads.incrementAndGet();
                return emptyResponse(request, -1L);
            }
            List<ModelEventPayload> payloads = new ArrayList<>();
            List<ModelEventStream> streams = new ArrayList<>();
            for (var requested : request.getRequests()) {
                String id = requested.getModelId();
                int ordinal = ids.indexOf(id);
                long first = ordinal * 2L;
                List<ModelEventMembership> memberships = new ArrayList<>();
                for (int revision = 0; revision < 2; revision++) {
                    if (revision <= requested.getLastSequenceNumber()) {
                        continue;
                    }
                    long stateIndex = first + revision;
                    payloads.add(new ModelEventPayload(stateIndex,
                                                       new Message(new HistoricalReplace(id, revision))
                                                               .serialize(serializer)));
                    // Stored histories supplied by an EventStoreClient may require an earlier view even for
                    // direct applies. Different commits deliberately do not qualify for same-commit reuse.
                    memberships.add(new ModelEventMembership(
                            revision, stateIndex, -1L, "replace-" + stateIndex, 0, null));
                }
                streams.add(new ModelEventStream(id,
                                                 new ModelHeadState(id, HistoricalModel.class.getSimpleName(),
                                                                    1L, first + 1L, true, false), memberships));
            }
            return new GetModelEventsResult(request.getRequestId(), 127L, payloads, streams);
        });
        ModelReplayCursor loader = new ModelReplayCursor(
                client, serializer, mock(EntityHelper.class), new MutationPlan.Compiler(List.of()),
                NoOpCache.INSTANCE, null, null, mock(ModelRepository.class));
        List<MutationPlan.ResolvedModel> targets = ids.stream()
                .map(id -> new MutationPlan.ResolvedModel(
                        id, HistoricalModel.class, MutationPlan.Access.READ_ONLY, List.of("id"))).toList();

        var loaded = loader.session().reconstruct(targets, ModelReadBoundary.current());

        assertEquals(64, historicalReads.get());
        for (var entity : loaded.entities().values()) {
            HistoricalModel value = (HistoricalModel) entity.get();
            assertEquals(1, value.revision());
            assertEquals(Thread.currentThread().getName(), value.replayThread());
        }
    }

    @Test
    void eventRefreshStagesItsCacheWriteUntilTheTrackerCanCheckEntryIdentity() {
        JacksonSerializer serializer = new JacksonSerializer();
        LocalClient client = LocalClient.newInstance(null);
        try (DefaultCache cache = new DefaultCache()) {
            String id = "deferred-replay";
            client.getEventStoreClient().commitModels(new CommitModels(
                    "deferred", -1L, List.of(id),
                    List.of(ModelCommitStep.builder()
                                    .event(new Message(new CachedCreated(id)).serialize(serializer))
                                    .targets(List.of(ModelCommitTarget.builder().modelId(id)
                                                             .modelType(CachedReplayModel.class.getSimpleName())
                                                             .storeEvent(true).updateState(true)
                                                             .relationships(List.of()).build())).build()),
                    ModelConflictPolicy.ACCEPT, Guarantee.STORED, true)).join();
            ModelReplayCursor cursor = new ModelReplayCursor(
                    client.getEventStoreClient(), serializer, mock(EntityHelper.class),
                    new MutationPlan.Compiler(List.of()), cache, null, null, null);

            ModelCacheTracker.RefreshedBatch refreshed = cursor.refresh(Map.of(id, CachedReplayModel.class), 0L);

            assertNull(cache.get(id));
            assertEquals(new CachedReplayModel(id), refreshed.cacheUpdates().get(id).get());
            // Ordinary reconstruction keeps its existing immediate cache publication path.
            cursor.session().reconstruct(List.of(new MutationPlan.ResolvedModel(
                    id, CachedReplayModel.class, MutationPlan.Access.READ_ONLY, List.of("id"))),
                                         ModelReadBoundary.current());
            assertEquals(new CachedReplayModel(id), ((io.fluxzero.sdk.modeling.Entity<?>) cache.get(id)).get());
        } finally {
            client.shutDown();
        }
    }

    @Test
    void eventRefreshStagesMissingHeadRemovalUntilTheTrackerCanCheckEntryIdentity() {
        EventStoreClient client = mock(EventStoreClient.class);
        when(client.getModelEvents(any())).thenAnswer(invocation -> emptyResponse(invocation.getArgument(0), 1L));
        try (DefaultCache cache = new DefaultCache()) {
            String id = "deleted-replay";
            var current = ImmutableModelRoot.<CachedReplayModel>builder().id(id).type(CachedReplayModel.class)
                    .value(new CachedReplayModel(id)).stateIndex(0L).sequenceNumber(0L).build();
            cache.put(id, current);
            ModelReplayCursor cursor = new ModelReplayCursor(
                    client, new JacksonSerializer(), mock(EntityHelper.class),
                    new MutationPlan.Compiler(List.of()), cache, null, null, null);

            ModelCacheTracker.RefreshedBatch refreshed = cursor.refresh(Map.of(id, CachedReplayModel.class), 1L);

            assertSame(current, cache.get(id));
            assertTrue(refreshed.cacheUpdates().containsKey(id));
            assertNull(refreshed.cacheUpdates().get(id));
        }
    }

    @Model(searchable = false)
    private record CachedReplayModel(@EntityId String id) {
        @Apply
        static CachedReplayModel create(CachedCreated event) {
            return new CachedReplayModel(event.id());
        }
    }

    private record CachedCreated(String id) {
    }

    @Model(searchable = false, cached = false)
    private record HistoricalModel(@EntityId String id, int revision, String replayThread) {
        @Apply
        static HistoricalModel replace(HistoricalReplace event) {
            return new HistoricalModel(event.id(), event.revision(), Thread.currentThread().getName());
        }
    }

    private record HistoricalReplace(String id, int revision) {
    }

    @Model(searchable = false, cached = false)
    private record ReplayContextModel(@EntityId String id, Instant timestamp, String context) {
        @Apply
        static ReplayContextModel create(ReplayContextCreated event) {
            ReplayContextModel model = new ReplayContextModel(
                    event.id(), Fluxzero.currentTime(), replayContextMarker.get());
            if (event.changeContext()) {
                replayContextMarker.set("changed-by-" + event.id());
            }
            return model;
        }
    }

    private record ReplayContextCreated(String id, boolean changeContext) {
    }

    @Test
    void exactContextUsesUnchangedAuthoritativeDocumentWhenHistoryIsIncomplete() {
        String modelId = "incomplete-document";
        long boundary = 42L;
        ModelHeadState head = new ModelHeadState(
                modelId, CurrentDocument.class.getSimpleName(),
                1L, 40L, false, false);
        EventStoreClient client = mock(EventStoreClient.class);
        when(client.getModelEvents(any())).thenAnswer(invocation -> {
            GetModelEvents request = invocation.getArgument(0);
            return new GetModelEventsResult(
                    request.getRequestId(), boundary, List.of(),
                    List.of(new ModelEventStream(modelId, head, List.of())));
        });
        ModelReplayCursor.DocumentReader documentReader = mock(
                ModelReplayCursor.DocumentReader.class);
        CurrentDocument value = new CurrentDocument(modelId, "current");
        when(documentReader.load(modelId, CurrentDocument.class, false))
                .thenReturn(new ModelReplayCursor.DocumentVersion(
                        ImmutableModelRoot.initial(
                                modelId, CurrentDocument.class, "id", value),
                        head));
        ModelReplayCursor loader = new ModelReplayCursor(
                client, new JacksonSerializer(), null, null, null, null,
                documentReader, mock(ModelRepository.class),
                ModelReplayCursor.EventBoundaryBarrier.NONE, currentDocumentTypes());
        MutationPlan.Resolution resolution = new MutationPlan.Resolution(
                List.of(new MutationPlan.ResolvedModel(
                        modelId, CurrentDocument.class,
                        MutationPlan.Access.READ_WRITE, List.of("id"))),
                List.of());

        CommitAttempt context = loader.context(
                resolution, ModelReadBoundary.state(boundary, false),
                Map.of(), null, null, true, false);

        assertEquals(boundary, context.readStateIndex());
        assertEquals(value, context.entity(modelId).get());
    }

    @Test
    void exactContextRejectsAuthoritativeDocumentThatMovedPastIncompleteHistory() {
        String modelId = "moved-incomplete-document";
        long boundary = 42L;
        ModelHeadState historicalHead = new ModelHeadState(
                modelId, CurrentDocument.class.getSimpleName(),
                1L, 40L, false, false);
        ModelHeadState currentHead = new ModelHeadState(
                modelId, CurrentDocument.class.getSimpleName(),
                2L, 43L, false, false);
        EventStoreClient client = mock(EventStoreClient.class);
        when(client.getModelEvents(any())).thenAnswer(invocation -> {
            GetModelEvents request = invocation.getArgument(0);
            return new GetModelEventsResult(
                    request.getRequestId(), boundary, List.of(),
                    List.of(new ModelEventStream(
                            modelId, historicalHead, List.of())));
        });
        ModelReplayCursor.DocumentReader documentReader = mock(
                ModelReplayCursor.DocumentReader.class);
        when(documentReader.load(modelId, CurrentDocument.class, false))
                .thenReturn(new ModelReplayCursor.DocumentVersion(
                        ImmutableModelRoot.initial(
                                modelId, CurrentDocument.class, "id",
                                new CurrentDocument(modelId, "moved")),
                        currentHead));
        ModelReplayCursor loader = new ModelReplayCursor(
                client, new JacksonSerializer(), null, null, null, null,
                documentReader, mock(ModelRepository.class),
                ModelReplayCursor.EventBoundaryBarrier.NONE, currentDocumentTypes());
        MutationPlan.Resolution resolution = new MutationPlan.Resolution(
                List.of(new MutationPlan.ResolvedModel(
                        modelId, CurrentDocument.class,
                        MutationPlan.Access.READ_WRITE, List.of("id"))),
                List.of());

        EventSourcingException failure = assertThrows(
                EventSourcingException.class,
                () -> loader.context(
                        resolution, ModelReadBoundary.state(boundary, false),
                        Map.of(), null, null, true, false));

        assertTrue(failure.getMessage().contains(
                "does not match incomplete historical head"));
    }

    @Test
    void acceptRebaseAdvancesToMovedAuthoritativeDocument() {
        String modelId = "advanced-incomplete-document";
        long requestedBoundary = 42L;
        long currentBoundary = 43L;
        ModelHeadState historicalHead = new ModelHeadState(
                modelId, CurrentDocument.class.getSimpleName(),
                1L, 40L, false, false);
        ModelHeadState currentHead = new ModelHeadState(
                modelId, CurrentDocument.class.getSimpleName(),
                2L, currentBoundary, false, false);
        EventStoreClient client = mock(EventStoreClient.class);
        when(client.getModelEvents(any())).thenAnswer(invocation -> {
            GetModelEvents request = invocation.getArgument(0);
            long boundary = request.getBoundary().stateIndex();
            ModelHeadState head = boundary == requestedBoundary
                    ? historicalHead : currentHead;
            return new GetModelEventsResult(
                    request.getRequestId(), boundary, List.of(),
                    List.of(new ModelEventStream(modelId, head, List.of())));
        });
        ModelReplayCursor.DocumentReader documentReader = mock(
                ModelReplayCursor.DocumentReader.class);
        CurrentDocument value = new CurrentDocument(modelId, "current");
        when(documentReader.load(modelId, CurrentDocument.class, false))
                .thenReturn(new ModelReplayCursor.DocumentVersion(
                        ImmutableModelRoot.initial(
                                modelId, CurrentDocument.class, "id", value),
                        currentHead));
        ModelReplayCursor loader = new ModelReplayCursor(
                client, new JacksonSerializer(), null, null, null, null,
                documentReader, mock(ModelRepository.class),
                ModelReplayCursor.EventBoundaryBarrier.NONE, currentDocumentTypes());
        MutationPlan.Resolution resolution = new MutationPlan.Resolution(
                List.of(new MutationPlan.ResolvedModel(
                        modelId, CurrentDocument.class,
                        MutationPlan.Access.READ_WRITE, List.of("id"))),
                List.of());

        CommitAttempt context = loader.context(
                resolution, ModelReadBoundary.state(requestedBoundary, false),
                Map.of(), null, null, true, false, true);

        assertEquals(currentBoundary, context.readStateIndex());
        assertEquals(value, context.entity(modelId).get());
        verify(client, times(2)).getModelEvents(any());
    }

    @Test
    void acceptRebaseWaitsForLaggingAuthoritativeDocument() {
        String modelId = "lagging-incomplete-document";
        long boundary = 42L;
        ModelHeadState head = new ModelHeadState(
                modelId, CurrentDocument.class.getSimpleName(),
                1L, 40L, false, false);
        EventStoreClient client = mock(EventStoreClient.class);
        when(client.getModelEvents(any())).thenAnswer(invocation -> {
            GetModelEvents request = invocation.getArgument(0);
            return new GetModelEventsResult(
                    request.getRequestId(), boundary, List.of(),
                    List.of(new ModelEventStream(modelId, head, List.of())));
        });
        when(client.trackModelUpdates(any())).thenReturn(
                CompletableFuture.completedFuture(
                        new TrackModelUpdatesResult(
                                0L, boundary, boundary,
                                boundary, List.of())));
        ModelReplayCursor.DocumentReader documentReader = mock(
                ModelReplayCursor.DocumentReader.class);
        CurrentDocument value = new CurrentDocument(modelId, "current");
        when(documentReader.load(modelId, CurrentDocument.class, false))
                .thenReturn(new ModelReplayCursor.DocumentVersion(
                                ImmutableModelRoot.initial(
                                        modelId, CurrentDocument.class, "id", null),
                                null),
                            new ModelReplayCursor.DocumentVersion(
                                    ImmutableModelRoot.initial(
                                            modelId, CurrentDocument.class, "id", value),
                                    head));
        ModelReplayCursor loader = new ModelReplayCursor(
                client, new JacksonSerializer(), null, null, null, null,
                documentReader, mock(ModelRepository.class),
                ModelReplayCursor.EventBoundaryBarrier.NONE, currentDocumentTypes());
        MutationPlan.Resolution resolution = new MutationPlan.Resolution(
                List.of(new MutationPlan.ResolvedModel(
                        modelId, CurrentDocument.class,
                        MutationPlan.Access.READ_WRITE, List.of("id"))),
                List.of());

        CommitAttempt context = loader.context(
                resolution, ModelReadBoundary.state(boundary, false),
                Map.of(), null, null, true, false, true);

        assertEquals(boundary, context.readStateIndex());
        assertEquals(value, context.entity(modelId).get());
        verify(client).getModelEvents(any());
        verify(documentReader, times(2)).load(
                modelId, CurrentDocument.class, false);
        verify(client).trackModelUpdates(any());
    }

    @Test
    void retriesCurrentGraphWhenADocumentAdvancesDuringReconstruction() {
        String modelId = "current-document";
        ModelHeadState firstHead = documentHead(modelId, 0L, 1L);
        ModelHeadState currentHead = documentHead(modelId, 1L, 2L);
        ModelHeadState currentDocumentHead = directDocumentHead(modelId, 1L, 2L);
        EventStoreClient client = mock(EventStoreClient.class);
        when(client.getModelGraph(any())).thenReturn(
                graphResponse(modelId, firstHead, 1L),
                graphResponse(modelId, currentHead, 2L));
        when(client.getModelEvents(any())).thenAnswer(invocation -> {
            GetModelEvents request = invocation.getArgument(0);
            long stateIndex = request.getBoundary().stateIndex();
            ModelHeadState head = stateIndex == 1L
                    ? directDocumentHead(modelId, 0L, 1L)
                    : directDocumentHead(modelId, 1L, 2L);
            return new GetModelEventsResult(
                    request.getRequestId(), stateIndex, List.of(),
                    List.of(new ModelEventStream(modelId, head, List.of())));
        });
        ModelReplayCursor.DocumentReader documentReader = mock(
                ModelReplayCursor.DocumentReader.class);
        when(documentReader.load(modelId, CurrentDocument.class, false))
                .thenReturn(new ModelReplayCursor.DocumentVersion(
                        ImmutableModelRoot.initial(
                                modelId, CurrentDocument.class, "id",
                                new CurrentDocument(modelId, "current")),
                        currentDocumentHead));
        ModelReplayCursor loader = new ModelReplayCursor(
                client, new JacksonSerializer(), null, null, null, null,
                documentReader, mock(ModelRepository.class),
                ModelReplayCursor.EventBoundaryBarrier.NONE, currentDocumentTypes());

        Graph<CurrentDocument> result = loader.graph(
                modelId, CurrentDocument.class, Graph.Options.DEFAULT,
                ModelReadBoundary.current(), "test", Map.of());

        assertEquals(new CurrentDocument(modelId, "current"), result.get());
        assertEquals(2L, result.stateIndex());
        verify(client, times(2)).getModelGraph(any());
    }

    @Test
    void exactGraphUsesUnchangedAuthoritativeDocumentWhenHistoryIsIncomplete() {
        String modelId = "exact-document";
        long boundary = 42L;
        ModelHeadState head = directDocumentHead(modelId, 2L, boundary);
        EventStoreClient client = mock(EventStoreClient.class);
        when(client.getModelGraph(any())).thenReturn(
                graphResponse(modelId, head, boundary));
        ModelReplayCursor.DocumentReader documentReader = mock(
                ModelReplayCursor.DocumentReader.class);
        CurrentDocument value = new CurrentDocument(modelId, "current");
        when(documentReader.load(modelId, CurrentDocument.class, false))
                .thenReturn(new ModelReplayCursor.DocumentVersion(
                        ImmutableModelRoot.initial(
                                modelId, CurrentDocument.class, "id", value),
                        head));
        ModelReplayCursor loader = new ModelReplayCursor(
                client, new JacksonSerializer(), null, null, null, null,
                documentReader, mock(ModelRepository.class),
                ModelReplayCursor.EventBoundaryBarrier.NONE, currentDocumentTypes());

        Graph<CurrentDocument> result = loader.graph(
                modelId, CurrentDocument.class, Graph.Options.DEFAULT,
                ModelReadBoundary.at(boundary), "test", Map.of());

        assertEquals(value, result.get());
        assertEquals(boundary, result.stateIndex());
        verify(client, never()).getModelEvents(any());
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void exactGraphResolvesAMissingInlineHeadBeforeChoosingDocumentReconstruction(boolean metadata) {
        String modelId = "exact-document-with-deferred-head";
        long boundary = 42L;
        ModelHeadState head = directDocumentHead(modelId, 2L, boundary);
        EventStoreClient client = mock(EventStoreClient.class);
        when(client.getModelGraph(any())).thenReturn(
                graphResponse(modelId, null, boundary));
        when(client.getModelEvents(any())).thenAnswer(invocation -> {
            GetModelEvents request = invocation.getArgument(0);
            return new GetModelEventsResult(
                    request.getRequestId(), boundary, List.of(),
                    List.of(new ModelEventStream(modelId, head, List.of())));
        });
        ModelReplayCursor.DocumentReader documentReader = mock(
                ModelReplayCursor.DocumentReader.class);
        CurrentDocument value = new CurrentDocument(modelId, "current");
        when(documentReader.load(modelId, CurrentDocument.class, false))
                .thenReturn(new ModelReplayCursor.DocumentVersion(
                        ImmutableModelRoot.initial(
                                modelId, CurrentDocument.class, "id", value),
                        head));
        ModelReplayCursor loader = new ModelReplayCursor(
                client, new JacksonSerializer(), null, null, null, null,
                documentReader, mock(ModelRepository.class),
                ModelReplayCursor.EventBoundaryBarrier.NONE, currentDocumentTypes());

        if (metadata) {
            var relations = loader.graphRelations(List.of(modelId), io.fluxzero.common.api.modeling.ModelRelationshipRead.Direction.PARENTS,
                    ModelReadBoundary.at(boundary), Map.of(), true, true);
            assertEquals(value, relations.models().get(modelId).entity().get().get());
            assertEquals(boundary, relations.boundary().stateIndex());
        } else {
            Graph<CurrentDocument> result = loader.graph(
                    modelId, CurrentDocument.class, Graph.Options.DEFAULT,
                    ModelReadBoundary.at(boundary), "test", Map.of());
            assertEquals(value, result.get());
            assertEquals(boundary, result.stateIndex());
        }
        verify(client).getModelEvents(any());
    }

    @Test
    void exactGraphUsesTheDurableDocumentHeadInsteadOfAReplayableInlineStreamHead() {
        String modelId = "exact-document-with-event-stream-head";
        long boundary = 42L;
        ModelHeadState streamHead = documentHead(modelId, -1L, boundary);
        ModelHeadState documentHead = directDocumentHead(modelId, 2L, boundary);
        EventStoreClient client = mock(EventStoreClient.class);
        when(client.getModelGraph(any())).thenReturn(
                graphResponse(modelId, streamHead, boundary));
        when(client.getModelEvents(any())).thenAnswer(invocation -> {
            GetModelEvents request = invocation.getArgument(0);
            return new GetModelEventsResult(
                    request.getRequestId(), boundary, List.of(),
                    List.of(new ModelEventStream(
                            modelId, documentHead, List.of())));
        });
        ModelReplayCursor.DocumentReader documentReader = mock(
                ModelReplayCursor.DocumentReader.class);
        CurrentDocument value = new CurrentDocument(modelId, "current");
        when(documentReader.load(modelId, CurrentDocument.class, false))
                .thenReturn(new ModelReplayCursor.DocumentVersion(
                        ImmutableModelRoot.initial(
                                modelId, CurrentDocument.class, "id", value),
                        documentHead));
        ModelReplayCursor loader = new ModelReplayCursor(
                client, new JacksonSerializer(), null, null, null, null,
                documentReader, mock(ModelRepository.class),
                ModelReplayCursor.EventBoundaryBarrier.NONE, currentDocumentTypes());

        Graph<CurrentDocument> result = loader.graph(
                modelId, CurrentDocument.class, Graph.Options.DEFAULT,
                ModelReadBoundary.at(boundary), "test", Map.of());

        assertEquals(value, result.get());
        assertEquals(boundary, result.stateIndex());
        verify(client).getModelEvents(any());
    }

    @Test
    void exactGraphWaitsForLaggingAuthoritativeDocument() {
        String modelId = "lagging-exact-document";
        long boundary = 42L;
        ModelHeadState head = directDocumentHead(modelId, 2L, boundary);
        EventStoreClient client = mock(EventStoreClient.class);
        when(client.getModelGraph(any())).thenReturn(
                graphResponse(modelId, head, boundary));
        when(client.trackModelUpdates(any())).thenReturn(
                CompletableFuture.completedFuture(
                        new TrackModelUpdatesResult(
                                0L, boundary, boundary,
                                boundary, List.of())));
        ModelReplayCursor.DocumentReader documentReader = mock(
                ModelReplayCursor.DocumentReader.class);
        CurrentDocument value = new CurrentDocument(modelId, "current");
        when(documentReader.load(modelId, CurrentDocument.class, false))
                .thenReturn(
                        new ModelReplayCursor.DocumentVersion(
                                ImmutableModelRoot.initial(
                                        modelId, CurrentDocument.class, "id", null),
                                null),
                        new ModelReplayCursor.DocumentVersion(
                                ImmutableModelRoot.initial(
                                        modelId, CurrentDocument.class, "id", value),
                                head));
        ModelReplayCursor loader = new ModelReplayCursor(
                client, new JacksonSerializer(), null, null, null, null,
                documentReader, mock(ModelRepository.class),
                ModelReplayCursor.EventBoundaryBarrier.NONE, currentDocumentTypes());

        Graph<CurrentDocument> result = loader.graph(
                modelId, CurrentDocument.class, Graph.Options.DEFAULT,
                ModelReadBoundary.at(boundary), "test", Map.of());

        assertEquals(value, result.get());
        verify(documentReader, times(2)).load(
                modelId, CurrentDocument.class, false);
        verify(client).trackModelUpdates(any());
        verify(client, never()).getModelEvents(any());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void exactGraphRejectsAuthoritativeDocumentThatMovedPastIncompleteHistory(boolean sameHeadRewrite) {
        String modelId = "moved-exact-document";
        long boundary = 42L;
        ModelHeadState historicalHead = directDocumentHead(modelId, 1L, boundary).withDocumentVersion("original");
        ModelHeadState currentHead = sameHeadRewrite ? historicalHead.withDocumentVersion("rewritten")
                : directDocumentHead(modelId, 2L, boundary + 1L);
        EventStoreClient client = mock(EventStoreClient.class);
        when(client.getModelGraph(any())).thenReturn(
                graphResponse(modelId, historicalHead, boundary));
        ModelReplayCursor.DocumentReader documentReader = mock(
                ModelReplayCursor.DocumentReader.class);
        when(documentReader.load(modelId, CurrentDocument.class, false))
                .thenReturn(new ModelReplayCursor.DocumentVersion(
                        ImmutableModelRoot.initial(
                                modelId, CurrentDocument.class, "id",
                                new CurrentDocument(modelId, "moved")),
                        currentHead));
        ModelReplayCursor loader = new ModelReplayCursor(
                client, new JacksonSerializer(), null, null, null, null,
                documentReader, mock(ModelRepository.class),
                ModelReplayCursor.EventBoundaryBarrier.NONE, currentDocumentTypes());

        EventSourcingException failure = assertThrows(
                EventSourcingException.class,
                () -> loader.graph(
                        modelId, CurrentDocument.class, Graph.Options.DEFAULT,
                        ModelReadBoundary.at(boundary), "test", Map.of()));

        assertTrue(failure.getMessage().contains(
                "moved while reconstructing graph boundary"));
        verify(client, never()).getModelEvents(any());
    }

    @Test
    void boundsCurrentGraphRetriesWhenADocumentKeepsAdvancing() {
        String modelId = "moving-document";
        ModelHeadState graphHead = documentHead(modelId, 0L, 1L);
        ModelHeadState currentHead = documentHead(modelId, 1L, 2L);
        EventStoreClient client = mock(EventStoreClient.class);
        when(client.getModelGraph(any())).thenReturn(
                graphResponse(modelId, graphHead, 1L));
        when(client.getModelEvents(any())).thenAnswer(invocation -> {
            GetModelEvents request = invocation.getArgument(0);
            return new GetModelEventsResult(
                    request.getRequestId(), 1L, List.of(),
                    List.of(new ModelEventStream(
                            modelId, directDocumentHead(modelId, 0L, 1L), List.of())));
        });
        ModelReplayCursor.DocumentReader documentReader = mock(
                ModelReplayCursor.DocumentReader.class);
        when(documentReader.load(modelId, CurrentDocument.class, false))
                .thenReturn(new ModelReplayCursor.DocumentVersion(
                        ImmutableModelRoot.initial(
                                modelId, CurrentDocument.class, "id",
                                new CurrentDocument(modelId, "current")),
                        currentHead));
        ModelReplayCursor loader = new ModelReplayCursor(
                client, new JacksonSerializer(), null, null, null, null,
                documentReader, mock(ModelRepository.class),
                ModelReplayCursor.EventBoundaryBarrier.NONE, currentDocumentTypes());

        assertThrows(
                EventSourcingException.class,
                () -> loader.graph(
                        modelId, CurrentDocument.class, Graph.Options.DEFAULT,
                        ModelReadBoundary.current(), "test", Map.of()));
        verify(client, times(8)).getModelGraph(any());
    }

    private static GetModelGraphResult graphResponse(
            String modelId,
            ModelHeadState head,
            long stateIndex) {
        return new GetModelGraphResult(
                0L, List.of(),
                new GetModelEventsResult(
                        0L, stateIndex, List.of(),
                        List.of(new ModelEventStream(
                                modelId, head, List.of()))));
    }

    private static ModelHeadState documentHead(
            String modelId,
            long sequenceNumber,
            long stateIndex) {
        return new ModelHeadState(
                modelId, CurrentDocument.class.getSimpleName(),
                sequenceNumber, stateIndex, true, false);
    }

    private static ModelHeadState directDocumentHead(
            String modelId,
            long sequenceNumber,
            long stateIndex) {
        return new ModelHeadState(
                modelId, CurrentDocument.class.getSimpleName(),
                sequenceNumber, stateIndex, false, false);
    }

    private static ModelTypeResolver currentDocumentTypes() {
        return new ModelTypeResolver() {
            @Override
            public String modelName(Class<?> modelType) {
                return modelType.getSimpleName();
            }

            @Override
            public Class<?> modelType(String modelName, String modelId) {
                if (!CurrentDocument.class.getSimpleName().equals(modelName)) {
                    throw new IllegalStateException(
                            "Unknown Model type " + modelName + " for " + modelId);
                }
                return CurrentDocument.class;
            }
        };
    }

    @Model(searchable = true, persistence = ModelPersistence.DOCUMENT, searchSettings = @SearchSettings(collection = "currentDocuments"))
    private record CurrentDocument(
            @EntityId String id,
            String value) {
    }

    @Test
    void chunksModelIdsAndPinsEveryLaterChunkToTheFirstResponse() {
        EventStoreClient client = mock(EventStoreClient.class);
        List<GetModelEvents> requests = new ArrayList<>();
        when(client.getModelEvents(any())).thenAnswer(invocation -> {
            GetModelEvents request = invocation.getArgument(0);
            requests.add(request);
            return emptyResponse(request, 42L);
        });
        ModelReplayCursor loader = new ModelReplayCursor(
                client, new ModelReplayCursor.Settings(2, 8, 4, 1_024L));
        List<GetModelEventsResult> pages = new ArrayList<>();

        long stateIndex = loader.load(
                List.of("a", "b", "c"), null,
                page -> pages.add(page.response()));

        assertEquals(42L, stateIndex);
        assertEquals(2, requests.size());
        assertNull(requests.getFirst().getBoundary().stateIndex());
        assertEquals(42L, requests.getLast().getBoundary().stateIndex());
        assertEquals(List.of("a", "b"), requests.getFirst().getRequests().stream()
                .map(request -> request.getModelId()).toList());
        assertEquals(List.of("c"), requests.getLast().getRequests().stream()
                .map(request -> request.getModelId()).toList());
        assertEquals(1_024L, requests.getFirst().getMaxBytes());
        assertEquals(2, pages.size());
    }

    @Test
    void eventBoundaryIsResolvedOnlyByTheFirstChunk() {
        EventStoreClient client = mock(EventStoreClient.class);
        List<GetModelEvents> requests = new ArrayList<>();
        when(client.getModelEvents(any())).thenAnswer(invocation -> {
            GetModelEvents request = invocation.getArgument(0);
            requests.add(request);
            return emptyResponse(request, 42L);
        });
        ModelReplayCursor loader = new ModelReplayCursor(
                client,
                new ModelReplayCursor.Settings(
                        2, 8, 4, 1_024L));
        LinkedHashMap<String, Long> cursors =
                new LinkedHashMap<>();
        cursors.put("a", -1L);
        cursors.put("b", -1L);
        cursors.put("c", -1L);

        var result = loader.load(
                cursors,
                ModelReadBoundary.commit("commit-991", 3),
                ignored -> {
                });

        assertEquals(42L, result.stateIndex());
        assertEquals(
                "commit-991",
                requests.getFirst().getBoundary().commitId());
        assertEquals(
                3,
                requests.getFirst().getBoundary().substep());
        assertNull(requests.getFirst().getBoundary().stateIndex());
        assertNull(requests.getLast().getBoundary().commitId());
        assertNull(requests.getLast().getBoundary().substep());
        assertEquals(42L, requests.getLast().getBoundary().stateIndex());
    }

    @Test
    void retriesAnUnmappedLegacyBoundaryAfterMigrationCatchesUp() {
        EventStoreClient client = mock(EventStoreClient.class);
        AtomicInteger reads = new AtomicInteger();
        when(client.getModelEvents(any())).thenAnswer(invocation -> {
            GetModelEvents request = invocation.getArgument(0);
            boolean exact = reads.getAndIncrement() > 0;
            return new GetModelEventsResult(
                    request.getRequestId(), exact ? 3L : 7L,
                    exact, List.of(), List.of());
        });
        List<Long> awaited = new ArrayList<>();
        ModelReplayCursor loader = new ModelReplayCursor(
                client, new ModelReplayCursor.Settings(2, 8, 4, 1_024L),
                eventIndex -> {
                    awaited.add(eventIndex);
                    return true;
                });

        var result = loader.load(
                Map.of(), ModelReadBoundary.eventOrCurrent(42L), ignored -> {
                });

        assertEquals(3L, result.stateIndex());
        assertEquals(2, reads.get());
        assertEquals(List.of(42L), awaited);
    }

    @Test
    void mappedLegacyBoundaryDoesNotConsultMigrationProgress() {
        EventStoreClient client = mock(EventStoreClient.class);
        when(client.getModelEvents(any())).thenAnswer(invocation -> {
            GetModelEvents request = invocation.getArgument(0);
            return new GetModelEventsResult(
                    request.getRequestId(), 3L,
                    true, List.of(), List.of());
        });
        ModelReplayCursor loader = new ModelReplayCursor(
                client, new ModelReplayCursor.Settings(2, 8, 4, 1_024L),
                eventIndex -> {
                    throw new AssertionError("Mapped reads must not query migration progress");
                });

        var result = loader.load(
                Map.of(), ModelReadBoundary.eventOrCurrent(42L), ignored -> {
                });

        assertEquals(3L, result.stateIndex());
    }

    @Test
    void failsWhenProcessedLegacyEventStillHasNoModelMapping() {
        EventStoreClient client = mock(EventStoreClient.class);
        when(client.getModelEvents(any())).thenAnswer(invocation -> {
            GetModelEvents request = invocation.getArgument(0);
            return new GetModelEventsResult(
                    request.getRequestId(), 7L,
                    false, List.of(), List.of());
        });
        ModelReplayCursor loader = new ModelReplayCursor(
                client, new ModelReplayCursor.Settings(2, 8, 4, 1_024L),
                eventIndex -> true);

        EventSourcingException failure = assertThrows(
                EventSourcingException.class,
                () -> loader.load(
                        Map.of(), ModelReadBoundary.eventOrCurrent(42L), ignored -> {
                        }));

        assertTrue(failure.getMessage().contains("legacy event 42"));
    }

    @Test
    void headOnlyLoadTransfersNoMembershipsAndPinsEveryChunk() {
        EventStoreClient client = mock(EventStoreClient.class);
        List<GetModelEvents> requests = new ArrayList<>();
        when(client.getModelEvents(any())).thenAnswer(invocation -> {
            GetModelEvents request = invocation.getArgument(0);
            requests.add(request);
            return new GetModelEventsResult(
                    request.getRequestId(), 42L, List.of(),
                    request.getRequests().stream()
                            .map(stream -> new ModelEventStream(
                                    stream.getModelId(),
                                    new ModelHeadState(
                                            stream.getModelId(),
                                            "example.Model",
                                            9L, 41L,
                                            true, false),
                                    List.of()))
                            .toList());
        });
        ModelReplayCursor loader = new ModelReplayCursor(
                client,
                new ModelReplayCursor.Settings(
                        2, 8, 4, 1_024L));

        var result = loader.loadHeads(
                List.of("a", "b", "c"),
                ModelReadBoundary.commit("commit-991", 3));

        assertEquals(42L, result.stateIndex());
        assertEquals(List.of("a", "b", "c"),
                     List.copyOf(result.heads().keySet()));
        assertEquals(
                List.of(0, 0, 0),
                requests.stream()
                        .flatMap(request ->
                                         request.getRequests().stream())
                        .map(request -> request.getMaxSize())
                        .toList());
        assertEquals(
                "commit-991",
                requests.getFirst().getBoundary().commitId());
        assertEquals(
                42L,
                requests.getLast().getBoundary().stateIndex());
    }

    @Test
    void pagesAStreamWithBoundedMembershipsAndKeepsThePinnedBoundary() {
        EventStoreClient client = mock(EventStoreClient.class);
        List<GetModelEvents> requests = new ArrayList<>();
        ModelHeadState head = new ModelHeadState("a", "example.A", 2L, 2L, true, false);
        when(client.getModelEvents(any())).thenAnswer(invocation -> {
            GetModelEvents request = invocation.getArgument(0);
            requests.add(request);
            long sequenceNumber = request.getRequests().getFirst().getLastSequenceNumber() + 1L;
            long stateIndex = sequenceNumber;
            return new GetModelEventsResult(
                    request.getRequestId(), 9L,
                    List.of(new ModelEventPayload(stateIndex, event("event-" + stateIndex))),
                    List.of(new ModelEventStream(
                            "a", head,
                            List.of(new ModelEventMembership(
                                    sequenceNumber, stateIndex,
                                    sequenceNumber == 0L
                                            ? -1L
                                            : sequenceNumber - 1L,
                                    "commit-" + stateIndex, 0, null)))));
        });
        ModelReplayCursor loader = new ModelReplayCursor(
                client, new ModelReplayCursor.Settings(4, 1, 1, 16L));

        long stateIndex = loader.load(List.of("a"), null, ignored -> {
        });

        assertEquals(9L, stateIndex);
        assertEquals(List.of(-1L, 0L, 1L), requests.stream()
                .map(request -> request.getRequests().getFirst().getLastSequenceNumber()).toList());
        assertNull(requests.getFirst().getBoundary().stateIndex());
        assertEquals(List.of(9L, 9L), requests.subList(1, 3).stream()
                .map(request -> request.getBoundary().stateIndex()).toList());
        assertEquals(List.of(1, 1, 1), requests.stream()
                .map(request -> request.getRequests().getFirst().getMaxSize()).toList());
    }

    @Test
    void prefetchesExactlyOneFollowingPageWhileApplyingTheCurrentPage() {
        EventStoreClient client = mock(EventStoreClient.class);
        BlockingQueue<GetModelEvents> requested = new LinkedBlockingQueue<>();
        ModelHeadState head = new ModelHeadState(
                "a", "example.A", 2L, 2L, true, false);
        when(client.getModelEvents(any())).thenAnswer(invocation -> {
            GetModelEvents request = invocation.getArgument(0);
            requested.add(request);
            return pageResponse(request, head);
        });
        ModelReplayCursor loader = new ModelReplayCursor(
                client, new ModelReplayCursor.Settings(4, 1, 1, 16L));
        AtomicInteger applied = new AtomicInteger();

        loader.load(List.of("a"), null, ignored -> {
            switch (applied.getAndIncrement()) {
                case 0 -> {
                    assertEquals(-1L, requestCursor(awaitRequest(requested)));
                    assertEquals(0L, requestCursor(awaitRequest(requested)));
                    assertTrue(requested.isEmpty(), "More than one page was prefetched");
                }
                case 1 -> assertEquals(1L, requestCursor(awaitRequest(requested)));
                case 2 -> assertTrue(requested.isEmpty(), "A page was requested beyond the pinned head");
                default -> throw new AssertionError("Unexpected replay page");
            }
        });

        assertEquals(3, applied.get());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void preservesCallerCursorsAfterPagingOrCallbackFailure(boolean failCallback) {
        LocalEventStoreClient client = mock(LocalEventStoreClient.class);
        ModelHeadState head = new ModelHeadState("a", "example.A", 2L, 2L, true, false);
        when(client.getModelEvents(any())).thenAnswer(invocation -> pageResponse(invocation.getArgument(0), head));
        ModelReplayCursor loader = new ModelReplayCursor(client, new ModelReplayCursor.Settings(4, 1, 1, 16L));
        LinkedHashMap<String, Long> cursors = new LinkedHashMap<>();
        cursors.put("a", -1L);
        AtomicInteger applied = new AtomicInteger();
        IllegalStateException failure = new IllegalStateException("callback failed");
        Runnable read = () -> loader.load(cursors, ModelReadBoundary.current(), ignored -> {
            applied.incrementAndGet();
            if (failCallback) { throw failure; }
        });

        if (failCallback) { assertSame(failure, assertThrows(IllegalStateException.class, read::run)); }
        else { read.run(); }

        assertEquals(failCallback ? 1 : 3, applied.get());
        assertEquals(Map.of("a", -1L), cursors);
    }

    @Test
    void keepsLocalMultiPageReplayOnTheCallingThread() {
        LocalEventStoreClient client = mock(LocalEventStoreClient.class);
        Thread callingThread = Thread.currentThread();
        ModelHeadState head = new ModelHeadState(
                "a", "example.A", 1L, 1L, true, false);
        when(client.getModelEvents(any())).thenAnswer(invocation -> {
            assertSame(callingThread, Thread.currentThread());
            return pageResponse(invocation.getArgument(0), head);
        });
        ModelReplayCursor loader = new ModelReplayCursor(
                client, new ModelReplayCursor.Settings(4, 1, 1, 16L));
        AtomicInteger applied = new AtomicInteger();

        loader.load(List.of("a"), null, ignored -> applied.incrementAndGet());

        assertEquals(2, applied.get());
    }

    @Test
    void cancelsPrefetchWhenApplyingTheCurrentPageFails() throws Exception {
        EventStoreClient client = mock(EventStoreClient.class);
        CountDownLatch prefetchStarted = new CountDownLatch(1);
        CountDownLatch prefetchInterrupted = new CountDownLatch(1);
        CountDownLatch prefetchFinished = new CountDownLatch(1);
        CountDownLatch blockPrefetch = new CountDownLatch(1);
        AtomicInteger requests = new AtomicInteger();
        ModelHeadState head = new ModelHeadState(
                "a", "example.A", 1L, 1L, true, false);
        when(client.getModelEvents(any())).thenAnswer(invocation -> {
            GetModelEvents request = invocation.getArgument(0);
            if (requests.getAndIncrement() == 0) {
                return pageResponse(request, head);
            }
            prefetchStarted.countDown();
            try {
                blockPrefetch.await();
                throw new AssertionError("Cancelled prefetch unexpectedly resumed");
            } catch (InterruptedException expected) {
                prefetchInterrupted.countDown();
                throw new EventSourcingException("Prefetch interrupted", expected);
            } finally {
                prefetchFinished.countDown();
            }
        });
        ModelReplayCursor loader = new ModelReplayCursor(
                client, new ModelReplayCursor.Settings(4, 1, 1, 16L));
        IllegalStateException expected = new IllegalStateException("Apply failed");

        try {
            IllegalStateException actual = assertThrows(
                    IllegalStateException.class,
                    () -> loader.load(List.of("a"), null, ignored -> {
                        await(prefetchStarted);
                        throw expected;
                    }));

            assertSame(expected, actual);
            assertTrue(prefetchInterrupted.await(2L, TimeUnit.SECONDS),
                       "The prefetched transport read was not interrupted");
            assertEquals(2, requests.get());
        } finally {
            blockPrefetch.countDown();
            if (prefetchStarted.getCount() == 0L) {
                assertTrue(prefetchFinished.await(2L, TimeUnit.SECONDS));
            }
        }
    }

    @Test
    void continuesWhenTheByteBoundAdvancesOnlyOneOfSeveralStreams() {
        EventStoreClient client = mock(EventStoreClient.class);
        AtomicInteger invocation = new AtomicInteger();
        ModelHeadState aHead = new ModelHeadState("a", "example.A", 0L, 0L, true, false);
        ModelHeadState bHead = new ModelHeadState("b", "example.B", 0L, 1L, true, false);
        when(client.getModelEvents(any())).thenAnswer(answer -> {
            GetModelEvents request = answer.getArgument(0);
            boolean first = invocation.getAndIncrement() == 0;
            ModelEventPayload payload = new ModelEventPayload(
                    first ? 0L : 1L, event(first ? "large-a" : "large-b"));
            return new GetModelEventsResult(
                    request.getRequestId(), 7L, List.of(payload),
                    first
                            ? List.of(
                                    new ModelEventStream(
                                            "a", aHead, List.of(new ModelEventMembership(
                                                    0L, 0L, -1L, "commit-a", 0, null))),
                                    new ModelEventStream("b", bHead, List.of()))
                            : List.of(new ModelEventStream(
                                    "b", bHead, List.of(new ModelEventMembership(
                                            0L, 1L, 0L, "commit-b", 0, null)))));
        });
        ModelReplayCursor loader = new ModelReplayCursor(
                client, new ModelReplayCursor.Settings(4, 8, 8, 1L));

        loader.load(List.of("a", "b"), null, ignored -> {
        });

        assertEquals(2, invocation.get());
    }

    @Test
    void rejectsMissingPayloadAndIncompleteHistory() {
        EventStoreClient missingPayloadClient = mock(EventStoreClient.class);
        when(missingPayloadClient.getModelEvents(any())).thenAnswer(invocation -> {
            GetModelEvents request = invocation.getArgument(0);
            return new GetModelEventsResult(
                    request.getRequestId(), 0L, List.of(),
                    List.of(new ModelEventStream(
                            "a", new ModelHeadState("a", "example.A", 0L, 0L, true, false),
                            List.of(new ModelEventMembership(0L, 0L, -1L, "commit", 0, null)))));
        });
        EventStoreClient incompleteClient = mock(EventStoreClient.class);
        when(incompleteClient.getModelEvents(any())).thenAnswer(invocation -> {
            GetModelEvents request = invocation.getArgument(0);
            return new GetModelEventsResult(
                    request.getRequestId(), 0L, List.of(),
                    List.of(new ModelEventStream(
                            "a", new ModelHeadState("a", "example.A", 0L, 0L, false, false), List.of())));
        });

        assertThrows(
                EventSourcingException.class,
                () -> new ModelReplayCursor(missingPayloadClient)
                        .load(List.of("a"), null, ignored -> {
                        }));
        assertThrows(
                EventSourcingException.class,
                () -> new ModelReplayCursor(incompleteClient)
                        .load(List.of("a"), null, ignored -> {
                        }));
    }

    @Test
    void membershipBudgetAlsoBoundsTheNumberOfStreamsPerChunk() {
        EventStoreClient client = mock(EventStoreClient.class);
        List<GetModelEvents> requests = new ArrayList<>();
        when(client.getModelEvents(any())).thenAnswer(invocation -> {
            GetModelEvents request = invocation.getArgument(0);
            requests.add(request);
            return emptyResponse(request, 42L);
        });
        ModelReplayCursor loader = new ModelReplayCursor(
                client, new ModelReplayCursor.Settings(4, 3, 2, 1_024L));

        loader.load(List.of("a", "b", "c", "d"), null, ignored -> {
        });

        assertEquals(List.of(3, 1), requests.stream()
                .map(request -> request.getRequests().size()).toList());
    }

    @Test
    void rejectsMembershipBeyondThePinnedHead() {
        EventStoreClient client = mock(EventStoreClient.class);
        when(client.getModelEvents(any())).thenAnswer(invocation -> {
            GetModelEvents request = invocation.getArgument(0);
            return new GetModelEventsResult(
                    request.getRequestId(), 1L,
                    List.of(new ModelEventPayload(1L, event("event"))),
                    List.of(new ModelEventStream(
                            "a", new ModelHeadState("a", "example.A", 0L, 0L, true, false),
                            List.of(new ModelEventMembership(0L, 1L, 0L, "commit", 0, null)))));
        });

        assertThrows(
                EventSourcingException.class,
                () -> new ModelReplayCursor(client)
                        .load(List.of("a"), null, ignored -> {
                        }));
    }

    private static GetModelEventsResult emptyResponse(GetModelEvents request, long stateIndex) {
        return new GetModelEventsResult(
                request.getRequestId(), stateIndex, List.of(),
                request.getRequests().stream()
                        .map(stream -> new ModelEventStream(stream.getModelId(), null, List.of()))
                        .toList());
    }

    private static GetModelEventsResult pageResponse(
            GetModelEvents request,
            ModelHeadState head) {
        long sequenceNumber = requestCursor(request) + 1L;
        return new GetModelEventsResult(
                request.getRequestId(), 9L,
                List.of(new ModelEventPayload(
                        sequenceNumber, event("event-" + sequenceNumber))),
                List.of(new ModelEventStream(
                        "a", head,
                        List.of(new ModelEventMembership(
                                sequenceNumber, sequenceNumber,
                                sequenceNumber == 0L ? -1L : sequenceNumber - 1L,
                                "commit-" + sequenceNumber, 0, null)))));
    }

    private static long requestCursor(GetModelEvents request) {
        return request.getRequests().getFirst().getLastSequenceNumber();
    }

    private static GetModelEvents awaitRequest(
            BlockingQueue<GetModelEvents> requests) {
        try {
            GetModelEvents result = requests.poll(2L, TimeUnit.SECONDS);
            assertTrue(result != null, "Expected replay page was not requested");
            return result;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError("Interrupted while awaiting replay request", e);
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            assertTrue(latch.await(2L, TimeUnit.SECONDS), "Expected prefetch did not start");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError("Interrupted while awaiting prefetch", e);
        }
    }

    private static SerializedMessage event(String value) {
        return new SerializedMessage(
                new Data<>(value.getBytes(), "event", 0),
                Metadata.empty(), value, 1L);
    }
}
