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

package io.fluxzero.common.api.tracking;

import io.fluxzero.common.Guarantee;
import io.fluxzero.common.MessageType;
import io.fluxzero.common.api.*;
import io.fluxzero.common.serialization.JsonUtils;
import io.fluxzero.common.websocket.WebSocketTransportCodec;
import io.fluxzero.common.websocket.WebSocketTransportCodecs;
import io.fluxzero.common.websocket.WebSocketTransportFormat;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static io.fluxzero.common.websocket.WebSocketTransportFormat.BINARY;
import static org.junit.jupiter.api.Assertions.*;

class TrackingResponseCodecTest {
    private static WebSocketTransportCodec codec(WebSocketTransportFormat format, boolean routed,
                                                   MixedTrackingResultCodec extension) {
        return WebSocketTransportCodecs.forFormat(format, JsonUtils.reader, extension == null
                ? List.of(TrackingWebSocketCodec.INSTANCE) : List.of(TrackingWebSocketCodec.INSTANCE, extension), routed);
    }

    private static ReadResult read() {
        var message = new SerializedMessage(new Data<>(new byte[]{1, 2, 3}, "Event", 0, Data.JSON_FORMAT),
                                            Metadata.empty(), "id", 1L);
        message.setIndex(42L);
        return new ReadResult(5L, new MessageBatch(new int[]{0, 64}, List.of(message), 42L,
                                                   new Position(new int[]{0, 64}, 40L), false), 23L);
    }

    @Test
    void mixedRepliesPreserveOrderPositionsAndEveryTiming() throws Exception {
        var position = new Position(List.of(new SegmentRange(0, 7, -1), new SegmentRange(7, 64, Long.MAX_VALUE)));
        var claim = new ClaimSegmentResult(4, position, new int[]{0, 64}, 33);
        var idle = new ClaimSegmentResult(7, Position.newPosition(), new int[]{0, 0}, 34);
        var empty = new ReadResult(9, new MessageBatch(new int[]{0, 0}, List.of(), null, null, true));
        var ack = new VoidResult(3, 32);
        var encoder = codec(BINARY, false, MixedTrackingResultCodec.ENCODER);
        var decoder = codec(BINARY, false, MixedTrackingResultCodec.DECODER);
        for (var batch : List.of(new ResultBatch(List.of(read(), ack)),
                                 new ResultBatch(List.of(claim, read())),
                                 new ResultBatch(List.of(ack, read(), claim, idle, empty)))) {
            for (var item : batch.getResults()) {
                item.setRequestReceivedTimestamp(111 + item.getRequestId());
                item.setResponseQueuedTimestamp(222 + item.getRequestId());
                item.setResponseSendStartTimestamp(333 + item.getRequestId());
            }
            byte[] bytes = encoder.encode(batch);
            assertNotNull(MixedTrackingResultCodec.DECODER.tryDecode(bytes, BINARY));
            var actual = assertInstanceOf(ResultBatch.class, decoder.decode(bytes));
            assertEquals(batch.getResults().size(), actual.getResults().size());
            for (int i = 0; i < actual.getResults().size(); i++) {
                var before = batch.getResults().get(i);
                var after = actual.getResults().get(i);
                assertEquals(before.getClass(), after.getClass());
                assertEquals(before.getRequestId(), after.getRequestId());
                assertEquals(before.getTimestamp(), after.getTimestamp());
                assertEquals(before.getRequestReceivedTimestamp(), after.getRequestReceivedTimestamp());
                assertEquals(before.getResponseQueuedTimestamp(), after.getResponseQueuedTimestamp());
                assertEquals(before.getResponseSendStartTimestamp(), after.getResponseSendStartTimestamp());
                if (before instanceof ClaimSegmentResult expected) {
                    var decoded = (ClaimSegmentResult) after;
                    assertEquals(expected.getPosition(), decoded.getPosition());
                    assertArrayEquals(expected.getSegment(), decoded.getSegment());
                } else if (before instanceof ReadResult expected) {
                    var decoded = ((ReadResult) after).getMessageBatch();
                    var original = expected.getMessageBatch();
                    assertEquals(original.getLastIndex(), decoded.getLastIndex());
                    assertEquals(original.getPosition(), decoded.getPosition());
                    assertArrayEquals(original.getSegment(), decoded.getSegment());
                    assertEquals(original.isCaughtUp(), decoded.isCaughtUp());
                    assertEquals(original.getSize(), decoded.getSize());
                    if (!decoded.isEmpty()) {
                        assertArrayEquals(new byte[]{1, 2, 3}, decoded.getMessages().getFirst().getData().getValue());
                    }
                }
            }
        }
    }

    @Test
    void unsupportedResultsAndRequestsKeepTheirOriginalBytes() throws Exception {
        var ack = new VoidResult(6, 32);
        var claim = new ClaimSegmentResult(7, new Position(8L), new int[]{0, 128}, 33);
        var request = new Read(MessageType.EVENT, "c", "t", 10, 0L, null, false, false, false, false, 0L, null);
        var store = new StorePosition(MessageType.EVENT, "c", new int[]{0, 128}, 8L, Guarantee.STORED);
        var mixed = new ResultBatch(List.of(read(), ack, claim));
        for (var format : WebSocketTransportFormat.values()) {
            var original = codec(format, false, null);
            var server = codec(format, false, MixedTrackingResultCodec.ENCODER);
            var client = codec(format, false, MixedTrackingResultCodec.DECODER);
            for (var value : List.<JsonType>of(request, store, new ClaimSegment(request),
                    new RequestBatch<>(List.of(request, store)), read(), claim, ack,
                    new ResultBatch(List.of(read(), read())), new ResultBatch(List.of(ack, claim)),
                    new ResultBatch(List.of(read(), ack, new ErrorResult(8, "fail"))),
                    new ResultBatch(List.of(read(), ack, new ReadResult(9, MessageBatch.requireConsumerFilter()))))) {
                assertArrayEquals(original.encode(value), server.encode(value));
                assertArrayEquals(original.encode(value), client.encode(value));
            }
            assertArrayEquals(original.encode(mixed), client.encode(mixed));
            if (format != BINARY) {
                assertArrayEquals(original.encode(mixed), server.encode(mixed));
            }
            var legacy = (ResultBatch) client.decode(original.encode(mixed));
            assertEquals(List.of(5L, 6L, 7L), legacy.getResults().stream().map(RequestResult::getRequestId).toList());
            assertEquals(32, legacy.getResults().get(1).getTimestamp());
            var decoded = assertInstanceOf(ClaimSegmentResult.class, legacy.getResults().getLast());
            assertEquals(33, decoded.getTimestamp());
            assertEquals(claim.getPosition(), decoded.getPosition());
            assertArrayEquals(claim.getSegment(), decoded.getSegment());
        }
    }

    @Test
    void routeSupportMustBeNegotiatedSeparately() throws Exception {
        var page = read();
        page.getMessageBatch().getMessages().getFirst().setRoute("orders");
        var batch = new ResultBatch(List.of(page, new VoidResult(6)));
        assertNull(MixedTrackingResultCodec.ENCODER.tryEncode(batch, BINARY, false));
        var encoded = MixedTrackingResultCodec.ENCODER.tryEncode(batch, BINARY, true);
        var actual = (ResultBatch) codec(BINARY, true, MixedTrackingResultCodec.DECODER).decode(encoded);
        assertEquals("orders", ((ReadResult) actual.getResults().getFirst())
                .getMessageBatch().getMessages().getFirst().getRoute());
    }

    @Test
    void oversizedAndTruncatedCollectionsAreRejectedBeforeMaterialization() throws Exception {
        var many = Collections.nCopies(TrackingWireCodec.MAX_COLLECTION_SIZE + 1,
                                       read().getMessageBatch().getMessages().getFirst());
        var page = new ReadResult(1, new MessageBatch(new int[]{0, 1}, many, 1L, null, false));
        var oversized = new ResultBatch(List.of(page, new VoidResult(2)));
        assertNull(MixedTrackingResultCodec.ENCODER.tryEncode(oversized, BINARY));
        var claim = new ClaimSegmentResult(2, null, new int[]{0, 1});
        var bytes = MixedTrackingResultCodec.ENCODER.tryEncode(new ResultBatch(List.of(read(), claim)), BINARY);
        for (int count : new int[]{-2, TrackingWireCodec.MAX_COLLECTION_SIZE}) {
            ByteBuffer.wrap(bytes).putInt(bytes.length - Integer.BYTES, count);
            assertThrows(IOException.class, () -> MixedTrackingResultCodec.DECODER.tryDecode(bytes, BINARY));
        }
    }

    @Test
    void malformedOrUnknownBatchesFailAsAWhole() throws Exception {
        var encoder = codec(BINARY, false, MixedTrackingResultCodec.ENCODER);
        var decoder = codec(BINARY, false, MixedTrackingResultCodec.DECODER);
        var bytes = encoder.encode(new ResultBatch(List.of(read(), new VoidResult(6))));
        for (int offset : new int[]{4, 5, 9}) {
            var invalid = bytes.clone();
            invalid[offset] = 100;
            assertThrows(IOException.class, () -> decoder.decode(invalid));
        }
        assertThrows(IOException.class, () -> decoder.decode(Arrays.copyOf(bytes, bytes.length - 1)));
        assertThrows(IOException.class, () -> decoder.decode(Arrays.copyOf(bytes, bytes.length + 1)));
    }
}
