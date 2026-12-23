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

import io.fluxzero.common.api.JsonType;
import io.fluxzero.common.api.RequestResult;
import io.fluxzero.common.api.ResultBatch;
import io.fluxzero.common.api.VoidResult;
import io.fluxzero.common.api.internal.BinaryWire;
import io.fluxzero.common.websocket.WebSocketPayloadCodec;
import io.fluxzero.common.websocket.WebSocketTransportFormat;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

import static io.fluxzero.common.api.tracking.TrackingWireCodec.*;
import static io.fluxzero.common.websocket.WebSocketTransportFormat.BINARY;

/**
 * Response-only extension for a binary batch containing both reads and tracking control results.
 * A peer must explicitly advertise support before the server selects the encoder. Pure reads keep
 * their original representation. A single unsupported result leaves the whole batch to the normal codec.
 */
public enum MixedTrackingResultCodec implements WebSocketPayloadCodec {
    /** Server side, for sessions with a compatible receiver. */
    ENCODER,
    /** Client side. Never changes the encoding of a request. */
    DECODER;

    private static final int MAGIC = 0x465A5452; // FZTR
    private static final int VERSION = 1;
    private static final int READ = 1, ACK = 2, CLAIM = 3;
    private static final int HEADER_BYTES = 1 + 5 * Long.BYTES;

    @Override
    public byte[] tryEncode(JsonType value, WebSocketTransportFormat format) throws IOException {
        return tryEncode(value, format, false);
    }

    @Override
    public byte[] tryEncode(JsonType value, WebSocketTransportFormat format, boolean routed) throws IOException {
        if (this != ENCODER || format != BINARY || !(value instanceof ResultBatch batch)) {
            return null;
        }
        List<RequestResult> results = batch.getResults();
        if (results.size() < 2 || results.size() > MAX_BATCH_SIZE) {
            return null;
        }
        boolean read = false, control = false;
        long bytes = Integer.BYTES + 1L + Integer.BYTES + (long) results.size() * HEADER_BYTES;
        for (RequestResult result : results) {
            if (result instanceof ReadResult page) {
                MessageBatch messages = page.getMessageBatch();
                if (messages == null || messages.isConsumerFilterRequired() || messages.getSegment() == null
                    || messages.getSegment().length != 2 || messages.getMessages() == null
                    || messages.getMessages().size() > MAX_COLLECTION_SIZE || oversized(messages.getPosition())
                    || !routed && hasRoutes(messages.getMessages())) {
                    return null;
                }
                read = true;
            } else if (result instanceof ClaimSegmentResult claim) {
                if (claim.getSegment() == null || claim.getSegment().length != 2 || oversized(claim.getPosition())) {
                    return null;
                }
                bytes += 3L * Integer.BYTES + (claim.getPosition() == null ? 0L
                        : 16L * claim.getPosition().getSegmentRanges().size());
                control = true;
            } else if (result instanceof VoidResult) {
                control = true;
            } else {
                return null;
            }
        }
        if (!read || !control || bytes > MAX_VALUE_BYTES) {
            return null;
        }
        // Avoid touching lazy payloads until the entire batch can use this encoding.
        for (RequestResult result : results) {
            if (result instanceof ReadResult page) {
                long size = readResultWireSize(page);
                if (size < 0) {
                    return null;
                }
                bytes += size - 5L * Long.BYTES;
                if (bytes > MAX_VALUE_BYTES) {
                    return null;
                }
            }
        }
        var out = new BinaryWire.Writer((int) bytes, MAX_VALUE_BYTES);
        out.writeInt(MAGIC);
        out.writeByte(VERSION);
        out.writeInt(results.size());
        for (RequestResult result : results) {
            out.writeByte(result instanceof ReadResult ? READ : result instanceof VoidResult ? ACK : CLAIM);
            writeResultHeader(out, result);
            if (result instanceof ReadResult page) {
                writePage(out, page.getMessageBatch());
            } else if (result instanceof ClaimSegmentResult claim) {
                out.writeInt(claim.getSegment()[0]);
                out.writeInt(claim.getSegment()[1]);
                writePosition(out, claim.getPosition());
            }
        }
        return out.toByteArray();
    }

    private static boolean oversized(Position position) {
        return position != null && position.getSegmentRanges().size() > MAX_COLLECTION_SIZE;
    }

    @Override
    public JsonType tryDecode(byte[] bytes, WebSocketTransportFormat format) throws IOException {
        if (this != DECODER || format != BINARY || bytes.length < Integer.BYTES
            || BinaryWire.peekInt(bytes, 0) != MAGIC) {
            return null;
        }
        if (bytes.length > MAX_VALUE_BYTES) {
            throw new IOException("Mixed tracking result exceeds maximum size");
        }
        var in = new BinaryWire.Reader(bytes, MAX_VALUE_BYTES);
        in.readInt();
        if (in.readUnsignedByte() != VERSION) {
            throw new IOException("Unsupported mixed tracking result version");
        }
        int count = in.readSize(MAX_BATCH_SIZE, "tracking results");
        if (count < 2 || count > in.available() / HEADER_BYTES) {
            throw new IOException("Invalid mixed tracking result count");
        }
        List<RequestResult> results = new ArrayList<>(count);
        boolean read = false, control = false;
        for (int i = 0; i < count; i++) {
            int type = in.readUnsignedByte();
            long id = in.readLong(), timestamp = in.readLong();
            long received = in.readLong(), queued = in.readLong(), started = in.readLong();
            RequestResult result = switch (type) {
                case READ -> new ReadResult(id, readPage(in), timestamp);
                case ACK -> new VoidResult(id, timestamp);
                case CLAIM -> {
                    int[] segment = {in.readInt(), in.readInt()};
                    yield new ClaimSegmentResult(id, readPosition(in), segment, timestamp);
                }
                default -> throw new IOException("Unknown tracking result type " + type);
            };
            read |= type == READ;
            control |= type != READ;
            result.setRequestReceivedTimestamp(received);
            result.setResponseQueuedTimestamp(queued);
            result.setResponseSendStartTimestamp(started);
            results.add(result);
        }
        if (!read || !control || in.available() != 0) {
            throw new IOException("Invalid mixed tracking result batch");
        }
        return new ResultBatch(results);
    }
}
