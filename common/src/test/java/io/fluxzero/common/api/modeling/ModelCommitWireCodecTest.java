/*
 * Copyright (c) Fluxzero IP B.V. or its affiliates. All Rights Reserved.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package io.fluxzero.common.api.modeling;

import io.fluxzero.common.Guarantee;
import io.fluxzero.common.api.Data;
import io.fluxzero.common.api.Metadata;
import io.fluxzero.common.api.RequestBatch;
import io.fluxzero.common.api.RequestResult;
import io.fluxzero.common.api.ResultBatch;
import io.fluxzero.common.api.SerializedMessage;
import io.fluxzero.common.serialization.JsonUtils;
import io.fluxzero.common.websocket.WebSocketTransportCodecs;
import io.fluxzero.common.websocket.WebSocketTransportFormat;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ModelCommitWireCodecTest {

    @Test
    void explicitIdentityFacetsAndAbsenceRoundTripWithoutCompactDowngrade() throws Exception {
        CommitModels ordinary = commit("identity-wire", false);
        ordinary.getSubsteps().getFirst().getEvent().setIndex(null);
        String owner = ordinary.getReadModelIds().getFirst();
        var observations = List.of(new ModelAliasObservation("known", owner), new ModelAliasObservation("missing", null));
        var relations = new CommitModelsWithRelationships(ordinary,
                List.of(new ModelRelationshipRead(owner, ModelRelationshipRead.Direction.CHILDREN, null)));
        var genericAliases = new CommitModelsWithAliasReads(relations, List.of(owner));
        var deadline = new ModelDeadlineUpdate(owner, "expiry", "schedule", null, true, null);
        CommitModels request = new CommitModelsWithIdentityReads(genericAliases, observations)
                .withDeadlineUpdates(List.of(deadline));
        ModelCommitValidator.validate(request);
        assertEquals(observations, request.getAliasObservations());
        assertTrue(JsonUtils.valueToTree(request).get("aliasObservations").get(1).get("expectedOwner").isNull());
        assertFalse(JsonUtils.valueToTree(ordinary).has("aliasObservations"));
        assertFalse(JsonUtils.valueToTree(ordinary).has("deadlineUpdates"));
        assertNull(ModelCommitWireCodec.tryEncode(new RequestBatch<>(List.of(request))));
        var lookup = new GetModelEventsByIdentity(List.of(new ModelEventStreamRequest("known", -1L, 0)),
                ModelReadBoundary.current(), 0, GetModelEventsByIdentity.Selection.ALIAS);
        assertNull(ModelEventWireCodec.tryEncode(lookup));
        assertNull(ModelEventWireCodec.tryEncode(new RequestBatch<>(List.of(lookup))));
        for (WebSocketTransportFormat format : WebSocketTransportFormat.values()) {
            var codec = WebSocketTransportCodecs.forFormat(format, JsonUtils.writer, List.of(ModelWebSocketCodec.INSTANCE));
            var batch = new RequestBatch<>(List.of(request, lookup));
            assertEquals(batch, codec.decode(codec.encode(batch)), format.toString());
        }
        var legacy = JsonUtils.writer.copy();
        legacy.setAnnotationIntrospector(new com.fasterxml.jackson.databind.introspect.JacksonAnnotationIntrospector() {
            @Override public List<com.fasterxml.jackson.databind.jsontype.NamedType> findSubtypes(
                    com.fasterxml.jackson.databind.introspect.Annotated annotated) {
                var types = super.findSubtypes(annotated);
                return types == null ? null : types.stream().filter(type -> type.getType() != CommitModelsWithIdentityReads.class
                        && type.getType() != GetModelEventsByIdentity.class).toList();
            }
        });
        for (var value : List.of(request, lookup)) {
            assertThrows(com.fasterxml.jackson.databind.exc.InvalidTypeIdException.class,
                    () -> legacy.readValue(JsonUtils.writer.writeValueAsBytes(value), io.fluxzero.common.api.JsonType.class));
        }
    }

    @Test
    void identityOnlyCommitsRoundTripWithOmittedEmptyFacets() throws Exception {
        CommitModels ordinary = commit("identity-only", false);
        var request = new CommitModelsWithIdentityReads(ordinary, List.of(new ModelAliasObservation("missing", null)));
        for (WebSocketTransportFormat format : WebSocketTransportFormat.values()) {
            var codec = WebSocketTransportCodecs.forFormat(format, JsonUtils.writer, List.of(ModelWebSocketCodec.INSTANCE));
            assertEquals(request, codec.decode(codec.encode(request)), format.toString());
        }
    }

    @Test
    void protectedAndOrdinaryCommitsShareTheCompactCodec() throws Exception {
        var request = commit("protected-wire", false);
        var batch = new RequestBatch<>(List.of(request));
        assertFalse(JsonUtils.valueToTree(request).has("protectedValueKeys"));
        assertEquals(batch, ModelCommitWireCodec.tryDecode(ModelCommitWireCodec.tryEncode(batch)));
        byte[] ordinary = ModelCommitWireCodec.tryEncode(batch);
        request.setProtectedValueKeys(List.of(List.of()));
        assertTrue(request.getProtectedValueKeys().isEmpty());
        assertArrayEquals(ordinary, ModelCommitWireCodec.tryEncode(batch));
        request.setProtectedValueKeys(List.of(List.of("fz-protected-1:one", "fz-protected-1:two")));
        assertEquals(batch, ModelCommitWireCodec.tryDecode(ModelCommitWireCodec.tryEncode(batch)));
        var mixed = new RequestBatch<>(List.of(commit("ordinary", false), request, commit("last", true)));
        assertEquals(mixed, ModelCommitWireCodec.tryDecode(ModelCommitWireCodec.tryEncode(mixed)));
        for (var format : WebSocketTransportFormat.values()) {
            var codec = WebSocketTransportCodecs.forFormat(format, JsonUtils.writer, List.of(ModelWebSocketCodec.INSTANCE));
            assertEquals(batch, codec.decode(codec.encode(batch)), format.toString());
            assertEquals(mixed, codec.decode(codec.encode(mixed)), format.toString());
        }
        request.setProtectedValueKeys(List.of(List.of("fz-protected-1:one"), List.of()));
        assertNull(ModelCommitWireCodec.tryEncode(batch));
        assertThrows(IllegalArgumentException.class, () -> ModelCommitValidator.validate(request));
        request.setProtectedValueKeys(List.of(List.of("ordinary")));
        assertThrows(IllegalArgumentException.class, () -> ModelCommitValidator.validate(request));
        request.setProtectedValueKeys(List.of(List.of("fz-protected-1:one", "fz-protected-1:one")));
        assertThrows(IllegalArgumentException.class, () -> ModelCommitValidator.validate(request));
    }

    @Test
    void outcomesRoundTripAndDoNotChangeOtherCommits() throws Exception {
        CommitModels ordinary = commit("ordinary", false), last = commit("last", true);
        CommitModels stored = withOutcome(commit("stored", false),
                                          new ModelOutcome(new Data<>(new byte[]{1, 2}, "order", 3, "custom")));
        CommitModels empty = withOutcome(commit("empty", true), new ModelOutcome(new Data<>(new byte[0], "order", 0)));
        var batch = new RequestBatch<>(List.of(ordinary));
        byte[] ordinaryBytes = ModelCommitWireCodec.tryEncode(batch);
        var mixed = new RequestBatch<>(List.of(ordinary, stored, empty, last));

        assertEquals(mixed, ModelCommitWireCodec.tryDecode(ModelCommitWireCodec.tryEncode(mixed)));
        for (var format : WebSocketTransportFormat.values()) {
            var codec = WebSocketTransportCodecs.forFormat(format, JsonUtils.writer, List.of(ModelWebSocketCodec.INSTANCE));
            assertEquals(mixed, codec.decode(codec.encode(mixed)), format.toString());
        }
        assertFalse(JsonUtils.valueToTree(ordinary).findParents("modelId").getFirst().has("outcome"));
        assertArrayEquals(ordinaryBytes, ModelCommitWireCodec.tryEncode(batch));
        assertSame(ordinary, ordinary.withoutOutcomes());
        CommitModels stripped = stored.withoutOutcomes();
        assertFalse(stripped.hasOutcomes());
        assertEquals(stored.getRequestId(), stripped.getRequestId());
        assertTrue(stored.hasOutcomes());
        // An older store receives exactly the bytes that an older client sends.
        assertArrayEquals(ModelCommitWireCodec.tryEncode(new RequestBatch<>(List.of(
                                  withOutcome(stored, null)))),
                          ModelCommitWireCodec.tryEncode(new RequestBatch<>(List.of(stripped))));
        assertEquals(1, stored.toMetric().getOutcomeCount());
        assertEquals(2L, stored.toMetric().getOutcomeBytes());
    }

    @Test
    void everyKindOfCommitCanBeSentWithoutOutcomes() {
        CommitModels stored = withOutcome(commit("kinds", false), new ModelOutcome(null));
        stored.setProtectedValueKeys(List.of(List.of("fz-protected-1:one")));
        String id = stored.getReadModelIds().getFirst();
        for (CommitModels request : List.of(
                new CommitModelsWithDocumentProjections(stored),
                new CommitModelsWithLiveMigrationDocuments(new CommitModels(
                        stored.getCommitId(), 1L, stored.getReadModelIds(), stored.getSubsteps(),
                        stored.getConflictPolicy(), stored.getGuarantee(), false, true)),
                new CommitModelsWithAliasReads(stored, List.of("alias")),
                new CommitModelsWithRelationships(stored, List.of(
                        new ModelRelationshipRead(id, ModelRelationshipRead.Direction.CHILDREN, null))),
                new CommitModelsWithIdentityReads(stored, List.of(new ModelAliasObservation("alias", id))),
                stored.withDeadlineUpdates(List.of(new ModelDeadlineUpdate(id, "expiry", "schedule", null, true, null))))) {
            CommitModels stripped = request.withoutOutcomes();
            assertSame(request.getClass(), stripped.getClass());
            assertFalse(stripped.hasOutcomes());
            assertEquals(request.getRequestId(), stripped.getRequestId());
            assertEquals(request.getProtectedValueKeys(), stripped.getProtectedValueKeys());
            assertEquals(request.getReadAliasIds(), stripped.getReadAliasIds());
            assertEquals(request.getReadRelationships(), stripped.getReadRelationships());
            assertEquals(request.getAliasObservations(), stripped.getAliasObservations());
            assertEquals(request.getDeadlineUpdates(), stripped.getDeadlineUpdates());
        }
    }

    private static CommitModels withOutcome(CommitModels commit, ModelOutcome outcome) {
        ModelCommitStep step = commit.getSubsteps().getFirst();
        ModelCommitTarget target = step.getTargets().getFirst().toBuilder().outcome(outcome).build();
        return new CommitModels(commit.getRequestId(), commit.getCommitId(), commit.getReadStateIndex(),
                                commit.getReadModelIds(), List.of(step.toBuilder().targets(List.of(target)).build()),
                                commit.getConflictPolicy(), commit.getGuarantee(), commit.isPossibleDuplicate(), false);
    }

    @Test
    void routedCommitEventsRequireAnExplicitNativeEnvelopeCapability() throws Exception {
        var commit = commit("routed", false);
        commit.getSubsteps().getFirst().getEvent().setRoute("partition/one");
        var batch = new RequestBatch<>(List.of(commit));
        assertNull(ModelCommitWireCodec.tryEncode(batch));
        assertEquals(batch, ModelCommitWireCodec.tryDecode(ModelCommitWireCodec.tryEncode(batch, true)));
        for (var format : WebSocketTransportFormat.values()) {
            var codec = WebSocketTransportCodecs.forFormat(format, JsonUtils.writer, List.of(ModelWebSocketCodec.INSTANCE));
            assertEquals(batch, codec.decode(codec.encode(batch)));
        }
    }

    @Test
    void deadlineEffectsRoundTripOnEveryTransport() throws Exception {
        CommitModels ordinary = commit("deadline-wire", false);
        ordinary.getSubsteps().getFirst().getEvent().setIndex(null);
        String owner = ordinary.getReadModelIds().getFirst();
        var schedule = new io.fluxzero.common.api.scheduling.SerializedSchedule("explicit-id", 1234L,
                new SerializedMessage(new Data<>(new byte[]{1}, "payload", 0), Metadata.empty(), "message", 0L), false);
        var request = new CommitModelsWithDeadlines(ordinary,
                List.of(new ModelDeadlineUpdate(owner, "expiry", "previous-id", schedule, true, 1200L)));
        ModelCommitValidator.validate(request);
        for (WebSocketTransportFormat format : WebSocketTransportFormat.values()) {
            var codec = WebSocketTransportCodecs.forFormat(format, JsonUtils.writer);
            var decoded = assertInstanceOf(RequestBatch.class, codec.decode(codec.encode(new RequestBatch<>(List.of(request)))));
            var received = assertInstanceOf(CommitModelsWithDeadlines.class, decoded.getRequests().getFirst());
            assertEquals(request.getDeadlineUpdates(), received.getDeadlineUpdates());
            assertEquals(request.getSubsteps(), received.getSubsteps());
        }
    }

    @Test
    void deadlineReevaluationRoundTripsAndOrdinaryResultsKeepTheirWireShape() throws Exception {
        var result = CommitModelsResult.reevaluateDeadlines(1L, "deadline", 1234L);
        assertFalse(result.isAccepted());
        assertEquals(1234L, result.forRequest(2L).getDeadlineReevaluationTime());
        assertFalse(JsonUtils.writer.writeValueAsString(CommitModelsResult.accepted(1L, "ordinary", List.of()))
                .contains("deadlineReevaluationTime"));
        for (WebSocketTransportFormat format : WebSocketTransportFormat.values()) {
            var codec = WebSocketTransportCodecs.forFormat(format, JsonUtils.writer);
            var decoded = assertInstanceOf(CommitModelsResult.class, codec.decode(codec.encode(result)));
            assertEquals(1234L, decoded.getDeadlineReevaluationTime());
            assertFalse(decoded.isAccepted());
            assertFalse(decoded.isRebaseRequired());
        }
    }

    @Test
    void previousScheduleIdentityMustNotBeBlank() {
        CommitModels ordinary = commit("invalid-cancellation", false);
        var invalid = new ModelDeadlineUpdate(ordinary.getReadModelIds().getFirst(), "expiry", " ", null, true, null);
        assertThrows(IllegalArgumentException.class, () -> ModelCommitValidator.validate(
                new CommitModelsWithDeadlines(ordinary, List.of(invalid))));
    }

    @Test
    void parentSearchExclusionPreservesLegacyWireDefaults() throws Exception {
        var legacy = ModelRelationship.builder().parentId("parent").parentType("Project").path("children")
                .deleteOnParentDeletion(true).build();
        String wire = JsonUtils.writer.writeValueAsString(legacy);
        assertFalse(wire.contains("searchExcluded"));
        assertFalse(JsonUtils.reader.readValue(wire, ModelRelationship.class).isSearchExcluded());
        var excluded = legacy.toBuilder().searchExcluded(true).build();
        assertEquals(excluded, JsonUtils.reader.readValue(
                JsonUtils.writer.writeValueAsString(excluded), ModelRelationship.class));
    }

    @Test
    void defaultMeansRetryWhileMissingLegacyWirePolicyKeepsItsMeaning() throws Exception {
        for (ModelConflictPolicy policy : new ModelConflictPolicy[]{null, ModelConflictPolicy.DEFAULT,
                ModelConflictPolicy.RETRY, ModelConflictPolicy.FAIL, ModelConflictPolicy.ACCEPT}) {
            CommitModels original = commit("policy-transport", false);
            CommitModels request = new CommitModels(original.getCommitId(), original.getReadStateIndex(),
                    original.getReadModelIds(), original.getSubsteps(), policy, original.getGuarantee(), false);
            ModelConflictPolicy expected = policy == null ? ModelConflictPolicy.ACCEPT
                    : policy == ModelConflictPolicy.DEFAULT ? ModelConflictPolicy.RETRY : policy;
            assertEquals(expected, ModelConflictPolicy.resolve(policy));
            for (WebSocketTransportFormat format : WebSocketTransportFormat.values()) {
                var codec = WebSocketTransportCodecs.forFormat(format, JsonUtils.writer);
                RequestBatch<?> decoded = assertInstanceOf(RequestBatch.class,
                        codec.decode(codec.encode(new RequestBatch<>(List.of(request)))));
                var received = assertInstanceOf(CommitModels.class, decoded.getRequests().getFirst());
                assertEquals(policy, received.getConflictPolicy(), format.toString());
                assertEquals(expected, ModelConflictPolicy.resolve(received.getConflictPolicy()));
            }
        }
        var json = JsonUtils.valueToTree(commit("omitted-policy", false));
        ((com.fasterxml.jackson.databind.node.ObjectNode) json).remove("conflictPolicy");
        assertNull(JsonUtils.writer.treeToValue(json, CommitModels.class).getConflictPolicy());
    }

    @Test
    void aliasReadsUseLosslessFallbackOnEveryTransport() throws Exception {
        CommitModels ordinary = commit("alias-transport", false);
        ordinary.getSubsteps().getFirst().getEvent().setIndex(null);
        CommitModels request = new CommitModelsWithAliasReads(new CommitModelsWithRelationships(ordinary,
                List.of(new ModelRelationshipRead("parent", ModelRelationshipRead.Direction.CHILDREN, null))),
                List.of(ordinary.getReadModelIds().getFirst()));
        ModelCommitValidator.validate(request);
        assertFalse(JsonUtils.valueToTree(ordinary).has("readAliasIds"));
        assertEquals("commitModelsWithAliasReads", JsonUtils.valueToTree(request).get("@type").asText());
        assertNull(ModelCommitWireCodec.tryEncode(new RequestBatch<>(List.of(request))));
        for (WebSocketTransportFormat format : WebSocketTransportFormat.values()) {
            var codec = WebSocketTransportCodecs.forFormat(format, JsonUtils.writer);
            RequestBatch<?> decoded = assertInstanceOf(RequestBatch.class,
                    codec.decode(codec.encode(new RequestBatch<>(List.of(request)))));
            assertEquals(request, decoded.getRequests().getFirst(), format.toString());
        }
        request.markPossibleDuplicate();
        assertTrue(request.isPossibleDuplicate());
        assertEquals(ordinary.getRequestId(), request.getRequestId());
    }

    @Test
    void receiversWithoutAliasCapabilityRejectTheRequestType() throws Exception {
        var legacy = JsonUtils.writer.copy();
        legacy.setAnnotationIntrospector(new com.fasterxml.jackson.databind.introspect.JacksonAnnotationIntrospector() {
            @Override
            public List<com.fasterxml.jackson.databind.jsontype.NamedType> findSubtypes(
                    com.fasterxml.jackson.databind.introspect.Annotated annotated) {
                var types = super.findSubtypes(annotated);
                return types == null ? null : types.stream()
                        .filter(type -> type.getType() != CommitModelsWithAliasReads.class).toList();
            }
        });
        CommitModels ordinary = commit("legacy-alias", false);
        CommitModels request = new CommitModelsWithAliasReads(ordinary, ordinary.getReadModelIds());
        byte[] bytes = JsonUtils.writer.writeValueAsBytes(request);
        assertThrows(com.fasterxml.jackson.databind.exc.InvalidTypeIdException.class,
                () -> legacy.readValue(bytes, io.fluxzero.common.api.JsonType.class));
    }

    @Test
    void independentDocumentsRetainBothRolesAndRelationshipReadsOnEveryTransport() throws Exception {
        CommitModels original = commit("document-roles", false);
        original.getSubsteps().getFirst().getEvent().setIndex(null);
        ModelCommitTarget target = original.singleTarget();
        var document = new io.fluxzero.common.api.search.SerializedDocument(target.getModelId(), null, null, "source",
                new io.fluxzero.common.api.Data<>(new byte[] {1}, "type", 0, "application/json"), null,
                java.util.Set.of(), java.util.Set.of());
        target = target.toBuilder().document(new ModelDocumentMutation("source", document))
                .documentProjection(new ModelDocumentMutation("projection", document.withCollection("projection"))).build();
        CommitModels base = new CommitModels(original.getCommitId(), original.getReadStateIndex(), original.getReadModelIds(),
                List.of(original.getSubsteps().getFirst().toBuilder().targets(List.of(target)).build()),
                original.getConflictPolicy(), original.getGuarantee(), false);
        assertThrows(IllegalArgumentException.class, () -> ModelCommitValidator.validate(base));
        CommitModels request = new CommitModelsWithDocumentProjections(new CommitModelsWithRelationships(base,
                List.of(new ModelRelationshipRead("parent", ModelRelationshipRead.Direction.CHILDREN, "children"))));
        assertEquals("commitModelsWithDocumentProjections", JsonUtils.valueToTree(request).get("@type").asText());
        var identityRequest = new CommitModelsWithIdentityReads(request, List.of(new ModelAliasObservation("missing", null)));
        ModelCommitValidator.validate(identityRequest);
        assertEquals(identityRequest, JsonUtils.writer.readValue(JsonUtils.writer.writeValueAsBytes(identityRequest),
                                                               CommitModels.class));
        assertNull(ModelCommitWireCodec.tryEncode(new RequestBatch<>(List.of(request))));
        for (WebSocketTransportFormat format : WebSocketTransportFormat.values()) {
            var codec = WebSocketTransportCodecs.forFormat(format, JsonUtils.writer);
            RequestBatch<?> decoded = assertInstanceOf(RequestBatch.class, codec.decode(codec.encode(new RequestBatch<>(List.of(request)))));
            assertEquals(request, decoded.getRequests().getFirst());
        }
        CommitModels aliases = new CommitModelsWithAliasReads(request, List.of(request.getReadModelIds().getFirst()));
        ModelCommitValidator.validate(aliases);
        for (WebSocketTransportFormat format : WebSocketTransportFormat.values()) {
            var codec = WebSocketTransportCodecs.forFormat(format, JsonUtils.writer);
            RequestBatch<?> decoded = assertInstanceOf(RequestBatch.class,
                    codec.decode(codec.encode(new RequestBatch<>(List.of(aliases)))));
            assertEquals(aliases, decoded.getRequests().getFirst());
        }
    }

    @Test
    void relationshipReadsUseADistinctLosslessWireType() throws Exception {
        CommitModels ordinary = commit("relationship-transport", false);
        CommitModels request = new CommitModelsWithRelationships(ordinary, List.of(
                new ModelRelationshipRead("parent", ModelRelationshipRead.Direction.CHILDREN, "children"),
                new ModelRelationshipRead("child", ModelRelationshipRead.Direction.PARENTS, null)));
        assertFalse(JsonUtils.valueToTree(ordinary).has("readRelationships"));
        assertEquals("commitModelsWithRelationships", JsonUtils.valueToTree(request).get("@type").asText());
        assertNull(ModelCommitWireCodec.tryEncode(new RequestBatch<>(List.of(request))));
        for (WebSocketTransportFormat format : WebSocketTransportFormat.values()) {
            var codec = WebSocketTransportCodecs.forFormat(format, JsonUtils.writer);
            RequestBatch<?> decoded = assertInstanceOf(RequestBatch.class,
                    codec.decode(codec.encode(new RequestBatch<>(List.of(request)))));
            CommitModelsWithRelationships restored = assertInstanceOf(CommitModelsWithRelationships.class,
                    decoded.getRequests().getFirst());
            assertEquals(request, restored, format.toString());
            assertEquals(ordinary.getRequestId(), restored.getRequestId());
        }
    }

    @Test
    void migrationFlagUsesJsonFallbackWithoutChangingOrdinaryCompactRequests()
            throws Exception {
        CommitModels ordinary = commit("ordinary", false);
        CommitModels migration = new CommitModels(
                ordinary.getCommitId(), ordinary.getReadStateIndex(),
                ordinary.getReadModelIds(), ordinary.getSubsteps(),
                ordinary.getConflictPolicy(), ordinary.getGuarantee(),
                ordinary.isPossibleDuplicate(), true);

        var ordinaryJson = JsonUtils.valueToTree(ordinary);
        var migrationJson = JsonUtils.valueToTree(migration);

        assertFalse(ordinaryJson.has("migration"));
        assertTrue(migrationJson.get("migration").asBoolean());
        assertTrue(JsonUtils.convertValue(
                migrationJson, CommitModels.class).isMigration());
        assertNull(ModelCommitWireCodec.tryEncode(
                new RequestBatch<>(List.of(migration))));
        assertTrue(ModelCommitWireCodec.tryEncode(
                new RequestBatch<>(List.of(ordinary))).length > 0);
    }

    @Test
    void binaryCodecRetainsSelfContainedEventsAndRejectsPreviewVersions() throws Exception {
        CommitModels commit = commit("native-😀", false);

        byte[] nativeBytes = ModelCommitWireCodec.tryEncode(new RequestBatch<>(List.of(commit)));

        RequestBatch<?> decoded = assertInstanceOf(
                RequestBatch.class, ModelCommitWireCodec.tryDecode(nativeBytes));
        SerializedMessage decodedEvent = assertInstanceOf(CommitModels.class, decoded.getRequests().getFirst())
                .getSubsteps().getFirst().getEvent();
        SerializedMessage expectedEvent = commit.getSubsteps().getFirst().getEvent();
        assertEquals(expectedEvent, decodedEvent);
        assertEquals(expectedEvent.getOriginalRevision(), decodedEvent.getOriginalRevision());
        assertTrue(decodedEvent.getData().byteArrayView() != null);

        nativeBytes[Integer.BYTES]--;
        assertThrows(IOException.class, () -> ModelCommitWireCodec.tryDecode(nativeBytes));
    }

    @Test
    void roundTripsSupportedRequestBatchWithoutChangingRequestIdentityOrMessageData() throws Exception {
        CommitModels first = commit("één-😀", false);
        CommitModels second = commit("two", true);

        byte[] encoded =
                ModelCommitWireCodec.tryEncode(new RequestBatch<>(List.of(first, second)));
        RequestBatch<?> decoded =
                assertInstanceOf(RequestBatch.class, ModelCommitWireCodec.tryDecode(encoded));

        CommitModels decodedFirst =
                assertInstanceOf(CommitModels.class, decoded.getRequests().getFirst());
        CommitModels decodedSecond =
                assertInstanceOf(CommitModels.class, decoded.getRequests().get(1));
        assertEquals(first.getRequestId(), decodedFirst.getRequestId());
        assertEquals(first.getCommitId(), decodedFirst.getCommitId());
        assertEquals(first.getReadStateIndex(), decodedFirst.getReadStateIndex());
        assertEquals(first.getReadModelIds(), decodedFirst.getReadModelIds());
        assertFalse(decodedFirst.isPossibleDuplicate());
        assertEquals(
                first.getSubsteps().getFirst().getTargets().getFirst(),
                decodedFirst.getSubsteps().getFirst().getTargets().getFirst());
        SerializedMessage expected = first.getSubsteps().getFirst().getEvent();
        SerializedMessage actual = decodedFirst.getSubsteps().getFirst().getEvent();
        assertArrayEquals(expected.getData().getValue(), actual.getData().getValue());
        assertEquals(expected.getData().getType(), actual.getData().getType());
        assertEquals(expected.getData().getRevision(), actual.getData().getRevision());
        assertEquals(expected.getData().getFormat(), actual.getData().getFormat());
        assertEquals(expected.getMetadata(), actual.getMetadata());
        assertEquals(expected.getSegment(), actual.getSegment());
        assertEquals(expected.getIndex(), actual.getIndex());
        assertEquals(expected.getSource(), actual.getSource());
        assertEquals(expected.getTarget(), actual.getTarget());
        assertEquals(expected.getRequestId(), actual.getRequestId());
        assertEquals(expected.getTimestamp(), actual.getTimestamp());
        assertEquals(expected.getMessageId(), actual.getMessageId());
        assertTrue(decodedSecond.isPossibleDuplicate());
    }

    @Test
    void roundTripsRequestBatchWhenDescriptorFieldsAreNotShared() throws Exception {
        CommitModels first = commit("one", false);
        CommitModels second =
                commit(
                        "two",
                        "other/type",
                        "OtherModel",
                        "other-source",
                        "other-target",
                        List.of("separately-read"));

        byte[] encoded =
                ModelCommitWireCodec.tryEncode(new RequestBatch<>(List.of(first, second)));
        RequestBatch<?> decoded =
                assertInstanceOf(RequestBatch.class, ModelCommitWireCodec.tryDecode(encoded));

        CommitModels actual =
                assertInstanceOf(CommitModels.class, decoded.getRequests().get(1));
        assertEquals(second.getReadModelIds(), actual.getReadModelIds());
        assertEquals(
                second.getSubsteps().getFirst().getTargets().getFirst(),
                actual.getSubsteps().getFirst().getTargets().getFirst());
        SerializedMessage expectedMessage = second.getSubsteps().getFirst().getEvent();
        SerializedMessage actualMessage = actual.getSubsteps().getFirst().getEvent();
        assertEquals(expectedMessage.getData().getFormat(), actualMessage.getData().getFormat());
        assertEquals(expectedMessage.getSource(), actualMessage.getSource());
        assertEquals(expectedMessage.getTarget(), actualMessage.getTarget());
    }

    @Test
    void roundTripsBatchWhenEventMessageIdsEqualCommitIds() throws Exception {
        CommitModels first = withEventMessageIdMatchingCommitId(commit("one", false));
        CommitModels second = withEventMessageIdMatchingCommitId(commit("één-😀", false));

        RequestBatch<?> decoded = assertInstanceOf(
                RequestBatch.class,
                ModelCommitWireCodec.tryDecode(
                        ModelCommitWireCodec.tryEncode(
                                new RequestBatch<>(List.of(first, second)))));

        for (int index = 0; index < decoded.getRequests().size(); index++) {
            CommitModels actual = assertInstanceOf(
                    CommitModels.class, decoded.getRequests().get(index));
            CommitModels expected = index == 0 ? first : second;
            assertEquals(
                    expected.getSubsteps().getFirst().getEvent().getMessageId(),
                    actual.getSubsteps().getFirst().getEvent().getMessageId());
        }
    }

    @Test
    void roundTripsSupportedAcceptedResultBatchIncludingTransportTimings() throws Exception {
        CommitModelsResult first = singleTargetResult(11L, "one", 101L, 501L);
        first.setRequestReceivedTimestamp(10L);
        first.setResponseQueuedTimestamp(20L);
        first.setResponseSendStartTimestamp(30L);
        CommitModelsResult second = result(12L, "two", 102L, null);

        byte[] encoded =
                ModelCommitWireCodec.tryEncode(new ResultBatch(List.of(first, second)));
        ResultBatch decoded =
                assertInstanceOf(ResultBatch.class, ModelCommitWireCodec.tryDecode(encoded));

        CommitModelsResult decodedFirst = assertInstanceOf(
                CommitModelsResult.class,
                ModelCommitWireCodec.restoreResultContext(
                        decoded.getResults().getFirst(), commit("one", false)));
        assertTrue(decodedFirst.hasSingleTargetResult());
        ModelUpdate decodedUpdate = decodedFirst.getUpdates().getFirst();
        ModelCommitTargetResult decodedTarget = decodedUpdate.getTargets().getFirst();
        assertEquals(101L, decodedUpdate.getStateIndex());
        assertEquals(501L, decodedUpdate.getEventIndex());
        assertEquals(7L, decodedTarget.getSequenceNumber());
        assertTrue(decodedTarget.isHistoryComplete());
        assertEquals(first.getRequestId(), decodedFirst.getRequestId());
        assertEquals(first.getCommitId(), decodedFirst.getCommitId());
        assertEquals(
                first.getUpdates().getFirst().getStateIndex(),
                decodedFirst.getUpdates().getFirst().getStateIndex());
        assertEquals(
                first.getUpdates().getFirst().getEventIndex(),
                decodedFirst.getUpdates().getFirst().getEventIndex());
        assertEquals(
                first.getUpdates().getFirst().getTargets().getFirst().getSequenceNumber(),
                decodedFirst.getUpdates().getFirst().getTargets().getFirst().getSequenceNumber());
        assertEquals(10L, decodedFirst.getRequestReceivedTimestamp());
        assertEquals(20L, decodedFirst.getResponseQueuedTimestamp());
        assertEquals(30L, decodedFirst.getResponseSendStartTimestamp());
        assertEquals(
                first.getCommitId(),
                decodedFirst.getUpdates().getFirst().getCommitId());
        assertEquals(
                first.getUpdates().getFirst().getTargets().getFirst().getModelId(),
                decodedFirst.getUpdates().getFirst().getTargets().getFirst().getModelId());
        assertThrows(UnsupportedOperationException.class,
                     () -> decodedFirst.getUpdates().clear());
        assertThrows(UnsupportedOperationException.class,
                     () -> decodedFirst.getUpdates().getFirst().getTargets().clear());
        CommitModelsResult decodedSecond = assertInstanceOf(
                CommitModelsResult.class,
                ModelCommitWireCodec.restoreResultContext(
                        decoded.getResults().get(1), commit("two", false)));
        assertEquals(second.getCommitId(), decodedSecond.getCommitId());
        assertEquals(
                second.getUpdates().getFirst().getTargets().getFirst().getModelId(),
                decodedSecond.getUpdates().getFirst().getTargets().getFirst().getModelId());
        assertEquals(
                second.getUpdates().getFirst().getStateIndex(),
                decodedSecond.getUpdates().getFirst().getStateIndex());
    }

    @Test
    void retainedTransportContextDoesNotChangeWireBytesOrDecodedCorrelation() throws Exception {
        CommitModels request = commit("transport", false);
        RequestResult owned = ModelCommitWireCodec.compactAcceptedResult(request, 101L, 501L, 7L, true);
        RequestResult scalar = ModelCommitWireCodec.compactAcceptedResult(
                request.getRequestId(), 101L, 501L, 7L, true);

        assertArrayEquals(ModelCommitWireCodec.tryEncode(scalar), ModelCommitWireCodec.tryEncode(owned));
        ResultBatch decoded = assertInstanceOf(ResultBatch.class,
                ModelCommitWireCodec.tryDecode(ModelCommitWireCodec.tryEncode(owned)));
        RequestResult received = decoded.getResults().getFirst();
        assertThrows(IllegalStateException.class, () -> ModelCommitWireCodec.materializeTransportResult(received));
        CommitModelsResult restored = assertInstanceOf(CommitModelsResult.class,
                ModelCommitWireCodec.restoreResultContext(received, request));
        assertEquals(request.getCommitId(), restored.getCommitId());
        assertEquals(request.singleTarget().getModelId(),
                restored.getUpdates().getFirst().getTargets().getFirst().getModelId());
        assertSame(restored, ModelCommitWireCodec.materializeTransportResult(restored));
    }

    @Test
    void materializesRuntimeResultForOrdinaryTransportsWithIdentityAndTiming() throws Exception {
        CommitModels request = commit("transport", false);
        RequestResult compact = ModelCommitWireCodec.compactAcceptedResult(request, 101L, 501L, 7L, true);
        compact.setRequestReceivedTimestamp(10L);
        compact.setResponseQueuedTimestamp(20L);
        compact.setResponseSendStartTimestamp(30L);

        RequestResult expanded = ModelCommitWireCodec.materializeTransportResult(compact);
        for (WebSocketTransportFormat format : List.of(WebSocketTransportFormat.JSON, WebSocketTransportFormat.CBOR)) {
            var codec = WebSocketTransportCodecs.forFormat(format, JsonUtils.writer);
            CommitModelsResult result = assertInstanceOf(CommitModelsResult.class, codec.decode(codec.encode(expanded)));
            assertEquals(request.getRequestId(), result.getRequestId());
            assertEquals(request.getCommitId(), result.getCommitId());
            assertEquals(101L, result.getUpdates().getFirst().getStateIndex());
            assertEquals(501L, result.getUpdates().getFirst().getEventIndex());
            assertEquals(request.singleTarget().getModelId(),
                    result.getUpdates().getFirst().getTargets().getFirst().getModelId());
            assertEquals(7L, result.getUpdates().getFirst().getTargets().getFirst().getSequenceNumber());
            assertTrue(result.getUpdates().getFirst().getTargets().getFirst().isHistoryComplete());
            assertEquals(10L, result.getRequestReceivedTimestamp());
            assertEquals(20L, result.getResponseQueuedTimestamp());
            assertEquals(30L, result.getResponseSendStartTimestamp());
        }
    }

    @Test
    void materializesTransportOwnedResultOnlyAfterRequestCorrelation() throws Exception {
        CommitModels request = commit("transport", false);
        RequestResult compact = ModelCommitWireCodec.compactAcceptedResult(
                request.getRequestId(), 101L, 501L, 7L, true);
        compact.setRequestReceivedTimestamp(10L);
        compact.setResponseQueuedTimestamp(20L);
        compact.setResponseSendStartTimestamp(30L);

        byte[] encoded = ModelCommitWireCodec.tryEncode(compact);
        ResultBatch decoded = assertInstanceOf(
                ResultBatch.class, ModelCommitWireCodec.tryDecode(encoded));
        CommitModelsResult result = assertInstanceOf(
                CommitModelsResult.class,
                ModelCommitWireCodec.restoreResultContext(
                        decoded.getResults().getFirst(), request));

        assertEquals(request.getRequestId(), result.getRequestId());
        assertEquals(request.getCommitId(), result.getCommitId());
        assertEquals(101L, result.getUpdates().getFirst().getStateIndex());
        assertEquals(501L, result.getUpdates().getFirst().getEventIndex());
        assertEquals(
                request.singleTarget().getModelId(),
                result.getUpdates().getFirst().getTargets().getFirst().getModelId());
        assertEquals(7L, result.getUpdates().getFirst().getTargets().getFirst().getSequenceNumber());
        assertTrue(result.getUpdates().getFirst().getTargets().getFirst().isHistoryComplete());
        assertEquals(10L, result.getRequestReceivedTimestamp());
        assertEquals(20L, result.getResponseQueuedTimestamp());
        assertEquals(30L, result.getResponseSendStartTimestamp());
    }

    @Test
    void supportsDuplicateHintAndFallsBackForRicherCommitShapes() throws Exception {
        CommitModels duplicate = commit("duplicate", false);
        duplicate.markPossibleDuplicate();
        byte[] duplicateBytes = ModelCommitWireCodec.tryEncode(
                new RequestBatch<>(List.of(duplicate)));
        RequestBatch<?> decodedDuplicate = assertInstanceOf(
                RequestBatch.class, ModelCommitWireCodec.tryDecode(duplicateBytes));
        assertTrue(assertInstanceOf(
                CommitModels.class,
                decodedDuplicate.getRequests().getFirst())
                           .isPossibleDuplicate());

        CommitModels withRelationships = commit("relationships", false);
        ModelCommitTarget target =
                withRelationships.getSubsteps().getFirst().getTargets().getFirst().toBuilder()
                        .updateRelationships(true)
                        .build();
        CommitModels rich =
                new CommitModels(
                        "rich",
                        1L,
                        List.of("rich"),
                        List.of(
                                ModelCommitStep.builder()
                                        .event(withRelationships.getSubsteps().getFirst().getEvent())
                                        .publishEvent(true)
                                        .targets(List.of(target))
                                        .build()),
                        ModelConflictPolicy.ACCEPT,
                        Guarantee.STORED,
                        false);
        assertNull(ModelCommitWireCodec.tryEncode(new RequestBatch<>(List.of(rich))));

        CommitModels base = commit("aliases", false);
        ModelCommitStep baseStep = base.getSubsteps().getFirst();
        CommitModels withAliases = new CommitModels(
                base.getCommitId(), base.getReadStateIndex(),
                base.getReadModelIds(),
                List.of(baseStep.toBuilder()
                        .targets(List.of(baseStep.getTargets().getFirst()
                                .toBuilder()
                                .aliases(List.of("alias"))
                                .build()))
                        .build()),
                base.getConflictPolicy(), base.getGuarantee(),
                base.isPossibleDuplicate());
        assertNull(ModelCommitWireCodec.tryEncode(
                new RequestBatch<>(List.of(withAliases))));

        CommitModels withoutType = commit("without-type", false);
        ModelCommitStep untypedStep = withoutType.getSubsteps().getFirst();
        assertNull(ModelCommitWireCodec.tryEncode(new RequestBatch<>(List.of(
                new CommitModels(
                        withoutType.getCommitId(), withoutType.getReadStateIndex(),
                        withoutType.getReadModelIds(),
                        List.of(untypedStep.toBuilder()
                                .targets(List.of(untypedStep.getTargets().getFirst()
                                        .toBuilder().modelType(null).build()))
                                .build()),
                        withoutType.getConflictPolicy(), withoutType.getGuarantee(),
                        withoutType.isPossibleDuplicate())))));

        CommitModels cascade = commit("cascade", false);
        ModelCommitStep cascadeStep = cascade.getSubsteps().getFirst();
        assertNull(ModelCommitWireCodec.tryEncode(new RequestBatch<>(List.of(
                new CommitModels(
                        cascade.getCommitId(), cascade.getReadStateIndex(),
                        cascade.getReadModelIds(),
                        List.of(cascadeStep.toBuilder()
                                .targets(List.of(cascadeStep.getTargets().getFirst()
                                        .toBuilder()
                                        .delete(true)
                                        .cascadeDelete(true)
                                        .build()))
                                .build()),
                        cascade.getConflictPolicy(), cascade.getGuarantee(),
                        cascade.isPossibleDuplicate())))));
    }

    @Test
    void rejectsTruncatedCompactPayload() throws Exception {
        byte[] encoded =
                ModelCommitWireCodec.tryEncode(new RequestBatch<>(List.of(commit("one", false))));

        assertThrows(
                IOException.class,
                () -> ModelCommitWireCodec.tryDecode(
                        java.util.Arrays.copyOf(encoded, encoded.length - 1)));
    }

    private static CommitModels commit(String id, boolean possibleDuplicate) {
        return commit(
                id,
                "application/octet-stream",
                "ModelType",
                "source",
                "target",
                List.of("model-" + id),
                possibleDuplicate);
    }

    private static CommitModels commit(
            String id,
            String format,
            String modelType,
            String source,
            String messageTarget,
            List<String> readModelIds) {
        return commit(id, format, modelType, source, messageTarget, readModelIds, false);
    }

    private static CommitModels commit(
            String id,
            String format,
            String modelType,
            String source,
            String messageTarget,
            List<String> readModelIds,
            boolean possibleDuplicate) {
        SerializedMessage event =
                new SerializedMessage(
                        new Data<>(new byte[] {1, 2, 3}, "type-" + id, 2, format),
                        Metadata.of("tenant", "demo", "trace", id),
                        3,
                        4L,
                        source,
                        messageTarget,
                        5,
                        6L,
                        "message-" + id,
                        null, null);
        ModelCommitTarget target =
                ModelCommitTarget.builder()
                        .modelId("model-" + id)
                        .modelType(modelType)
                        .expectedSequenceNumber(-1L)
                        .storeEvent(true)
                        .updateState(true)
                        .relationships(List.of())
                        .build();
        return new CommitModels(
                "commit-" + id,
                42L,
                readModelIds,
                List.of(
                        ModelCommitStep.builder()
                                .event(event)
                                .publishEvent(true)
                                .targets(List.of(target))
                                .build()),
                ModelConflictPolicy.ACCEPT,
                Guarantee.STORED,
                possibleDuplicate);
    }

    private static CommitModelsResult result(
            long requestId, String id, long stateIndex, Long eventIndex) {
        return CommitModelsResult.accepted(
                requestId,
                "commit-" + id,
                List.of(
                        new ModelUpdate(
                                ModelUpdateKind.COMMIT,
                                "commit-" + id,
                                0,
                                stateIndex,
                                eventIndex,
                                List.of(
                                        new ModelCommitTargetResult(
                                                "model-" + id,
                                                7L,
                                                true)))));
    }

    private static CommitModelsResult singleTargetResult(
            long requestId, String id, long stateIndex, Long eventIndex) {
        return CommitModelsResult.acceptedSingleTarget(
                requestId, "commit-" + id, stateIndex, eventIndex,
                "model-" + id, 7L, true);
    }

    private static CommitModels withEventMessageIdMatchingCommitId(
            CommitModels commit) {
        ModelCommitStep step = commit.getSubsteps().getFirst();
        SerializedMessage event = step.getEvent();
        SerializedMessage matchingEvent = new SerializedMessage(
                event.getData(), event.getMetadata(), event.getSegment(),
                event.getIndex(), event.getSource(), event.getTarget(),
                event.getRequestId(), event.getTimestamp(), commit.getCommitId(),
                event.getOriginalRevision(), event.getRoute());
        return new CommitModels(
                commit.getCommitId(), commit.getReadStateIndex(),
                commit.getReadModelIds(),
                List.of(step.toBuilder().event(matchingEvent).build()),
                commit.getConflictPolicy(), commit.getGuarantee(),
                commit.isPossibleDuplicate());
    }
}
