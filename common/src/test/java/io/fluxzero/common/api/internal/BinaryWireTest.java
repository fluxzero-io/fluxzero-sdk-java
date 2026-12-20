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

package io.fluxzero.common.api.internal;

import io.fluxzero.common.api.Data;
import io.fluxzero.common.api.Metadata;
import io.fluxzero.common.api.SerializedMessage;
import org.junit.jupiter.api.Test;

import java.io.EOFException;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BinaryWireTest {

    @Test
    void tracksOnlyRetainedCopiesAndReleasesEachOnce() throws Exception {
        var source = new SerializedMessage(new Data<>(new byte[128], "type", 1), Metadata.empty(), "id", 1L);
        byte[] frame = BinaryWire.encodeEnvelopes(List.of(source, source, source));
        var messages = BinaryWire.decodeEnvelopes(frame, frame.length);
        var bytes = new AtomicInteger();
        var counter = new BinaryWire.PayloadCopies(bytes::addAndGet);
        var other = new BinaryWire.PayloadCopies(ignored -> {});
        for (var message : messages) {
            assertEquals(128, counter.track(message));
            assertEquals(0, other.track(message));
        }
        assertEquals(0, counter.track(source));
        assertEquals(0, counter.track(BinaryWire.prepareEnvelope(source)));
        assertArrayEquals(frame, BinaryWire.encodeEnvelopes(messages));
        var data = messages.getFirst().getData();
        assertSame(frame, data.byteArrayView().array());
        assertEquals(0, bytes.get());
        assertSame(data.getValue(), data.getValue());
        assertEquals(128, bytes.get());
        other.release(messages.getFirst());
        assertEquals(128, bytes.get());
        messages.get(1).getData();
        for (var message : messages) {
            counter.release(message);
            assertEquals(128, message.getData().getValue().length);
            assertEquals(0, counter.track(message));
        }
        assertEquals(0, bytes.get());
    }

    @Test
    void balancesReleaseDuringTheFirstNotification() throws Exception {
        var source = new SerializedMessage(new Data<>(new byte[32], "type", 1), Metadata.empty(), "id", 1L);
        byte[] frame = BinaryWire.encodeEnvelope(source);
        var message = BinaryWire.decodeEnvelope(frame, frame.length);
        var deltas = new ArrayList<Integer>();
        var tracker = new AtomicReference<BinaryWire.PayloadCopies>();
        tracker.set(new BinaryWire.PayloadCopies(size -> {
            deltas.add(size);
            if (size > 0) {
                tracker.get().release(message);
            }
        }));
        assertEquals(32, tracker.get().track(message));
        assertEquals(32, message.getData().getValue().length);
        assertEquals(List.of(32, -32), deltas);
    }

    @Test
    void concurrentFirstReadersBalanceOneCopyWhenReleasedDuringNotification() throws Exception {
        byte[] payload = {1, 2, 3};
        var source = new SerializedMessage(new Data<>(payload, "type", 1), Metadata.empty(), "id", 1L);
        byte[] frame = BinaryWire.encodeEnvelope(source);
        var message = BinaryWire.decodeEnvelope(frame, frame.length);
        var deltas = new CopyOnWriteArrayList<Integer>();
        var notifying = new CompletableFuture<Void>();
        var resume = new CompletableFuture<Void>();
        var owner = new BinaryWire.PayloadCopies(delta -> {
            deltas.add(delta);
            if (delta > 0 && notifying.complete(null)) {
                // Simulate preemption after reporting the copy and before publishing the array.
                resume.join();
            }
        });
        assertEquals(payload.length, owner.track(message));
        var start = new CyclicBarrier(2);
        Callable<byte[]> read = () -> {
            start.await(5, TimeUnit.SECONDS);
            var data = message.getData();
            start.await(5, TimeUnit.SECONDS);
            return data.getValue();
        };
        try (var readers = Executors.newVirtualThreadPerTaskExecutor()) {
            var first = readers.submit(read);
            var second = readers.submit(read);
            try {
                notifying.get(5, TimeUnit.SECONDS);
                readers.submit(() -> owner.release(message)).get(5, TimeUnit.SECONDS);
            } finally {
                resume.complete(null);
            }
            assertArrayEquals(payload, first.get(5, TimeUnit.SECONDS));
            assertArrayEquals(payload, second.get(5, TimeUnit.SECONDS));
        }
        assertArrayEquals(payload, message.getData().getValue());
        assertEquals(List.of(payload.length, -payload.length), deltas);
    }

    @Test
    void reportsBackingArraysByIdentityWithoutDecodingTheEnvelope() throws Exception {
        var source = new SerializedMessage(new Data<>(new byte[]{1, 2}, "type", 1),
                                           Metadata.of("key", "value"), "message", 1L);
        byte[] frame = BinaryWire.encodeEnvelopes(List.of(source, source));
        var messages = BinaryWire.decodeEnvelopes(frame, frame.length);
        var buffers = new HashMap<Object, Integer>();
        assertTrue(BinaryWire.visitBackingBuffers(source, null, buffers::put));
        assertTrue(buffers.isEmpty());
        var prepared = BinaryWire.prepareEnvelope(source);
        assertTrue(BinaryWire.visitBackingBuffers(prepared, null, buffers::put));
        assertEquals(prepared.getBytes(), buffers.remove(null).longValue());
        var keys = new ArrayList<Object>();
        for (var message : messages) {
            Object previous = keys.isEmpty() ? null : keys.getLast();
            assertTrue(BinaryWire.visitBackingBuffers(message, previous, (key, size) -> {
                keys.add(key);
                buffers.put(key, size);
            }));
            for (String name : List.of("decodedData", "decodedMetadata")) {
                var field = message.getClass().getDeclaredField(name);
                field.setAccessible(true);
                assertNull(field.get(message));
            }
        }
        assertEquals(2, keys.size());
        assertSame(keys.getFirst(), keys.getLast());
        assertEquals(List.of(frame.length), List.copyOf(buffers.values()));
        var copy = BinaryWire.decodeEnvelopes(frame.clone(), frame.length).getFirst();
        assertTrue(BinaryWire.visitBackingBuffers(copy, keys.getLast(), buffers::put));
        assertEquals(2, buffers.size());
        copy.setData(source.getData());
        buffers.clear();
        assertFalse(BinaryWire.visitBackingBuffers(copy, keys.getLast(), buffers::put));
        assertTrue(buffers.isEmpty());
    }

    @Test
    void roundTripsPrimitivesStringsArraysAndEnvelopeWithoutCopyingTheEnvelope() throws Exception {
        BinaryWire.Writer writer = new BinaryWire.Writer(1, 4096);
        SerializedMessage message = new SerializedMessage(
                new Data<>(new byte[]{1, 2, 3}, "type", 1, "json"),
                Metadata.of("key", "value"), "message", 1L);
        writer.writeBoolean(true);
        writer.writeInt(42);
        writer.writeLong(43L);
        writer.writeNullableInt(null);
        writer.writeNullableLong(44L);
        writer.writeString("hé 😀");
        writer.writeBytes(new byte[]{5, 6});
        writer.writeLongs(new long[]{7L, 8L});
        writer.writeEnvelope(message);

        byte[] encoded = writer.toByteArray();
        BinaryWire.Reader reader = new BinaryWire.Reader(encoded, 4096);
        assertTrue(reader.readBoolean());
        assertEquals(42, reader.readInt());
        assertEquals(43L, reader.readLong());
        assertNull(reader.readNullableInt());
        assertEquals(44L, reader.readNullableLong());
        assertEquals("hé 😀", reader.readString());
        assertArrayEquals(new byte[]{5, 6}, reader.readBytes());
        assertArrayEquals(new long[]{7L, 8L}, reader.readLongs(2));
        SerializedMessage decoded = reader.readEnvelope();
        assertSame(encoded, decoded.getData().byteArrayView().array());
        assertArrayEquals(message.getData().getValue(), decoded.getData().getValue());
        assertEquals(0, reader.available());
    }

    @Test
    void decodesExactlyOneEnvelopeFromARangeWithoutCopyingPayloadOrMetadata() throws Exception {
        var message = new SerializedMessage(new Data<>(new byte[]{1, 2, 3}, "type", 1, "json"),
                Metadata.of("key", "value"), "message", 1L);
        byte[] envelope = BinaryWire.encodeEnvelope(message);
        byte[] surrounded = new byte[envelope.length + 10];
        System.arraycopy(envelope, 0, surrounded, 5, envelope.length);
        var decoded = BinaryWire.decodeEnvelope(surrounded, 5, envelope.length, 4096);
        assertSame(surrounded, decoded.getData().byteArrayView().array());
        assertSame(surrounded, decoded.getMetadata().toData().byteArrayView().array());
        assertEquals(message, decoded);
        assertThrows(IOException.class,
                () -> BinaryWire.decodeEnvelope(surrounded, 5, envelope.length + 1, 4096));
        assertThrows(IOException.class,
                () -> BinaryWire.decodeEnvelope(surrounded, 5, envelope.length - 1, 4096));
        assertThrows(IOException.class,
                () -> BinaryWire.decodeEnvelope(surrounded, -1, envelope.length, 4096));
    }

    @Test
    void validatesExactSizesBooleanMarkersAndTruncation() throws Exception {
        BinaryWire.Writer exact = new BinaryWire.Writer(Integer.BYTES, 16);
        exact.writeInt(1);
        assertEquals(Integer.BYTES, exact.toExactByteArray().length);

        BinaryWire.Writer shortWriter = new BinaryWire.Writer(2, 16);
        shortWriter.writeByte(2);
        assertThrows(IllegalStateException.class, shortWriter::toExactByteArray);

        assertThrows(IOException.class,
                     () -> new BinaryWire.Reader(new byte[]{2}, 1).readBoolean());
        assertThrows(EOFException.class,
                     () -> new BinaryWire.Reader(new byte[]{0, 0, 0}, 4).readInt());
        assertThrows(IOException.class,
                     () -> new BinaryWire.Reader(new byte[]{0, 0, 0, 2}, 1).readBytes());
    }

    @Test
    void sizingPrimitivesExactlyMatchTheirWireEncoding() {
        for (String value : new String[]{null, "plain", "hé 😀", Character.toString((char) 0xd800)}) {
            BinaryWire.Writer writer = new BinaryWire.Writer(BinaryWire.stringSize(value), 128);
            writer.writeString(value);
            assertEquals(BinaryWire.stringSize(value), writer.toExactByteArray().length);
        }

        int expectedSize =
                BinaryWire.nullableLongSize(42L)
                + BinaryWire.nullableLongSize(null)
                + BinaryWire.bytesSize(new byte[]{1, 2, 3})
                + BinaryWire.bytesSize(null)
                + BinaryWire.longsSize(new long[]{4L, 5L})
                + BinaryWire.longsSize(null);
        BinaryWire.Writer writer = new BinaryWire.Writer(expectedSize, 128);
        writer.writeNullableLong(42L);
        writer.writeNullableLong(null);
        writer.writeBytes(new byte[]{1, 2, 3});
        writer.writeBytes(null);
        writer.writeLongs(new long[]{4L, 5L});
        writer.writeLongs(null);
        assertEquals(expectedSize, writer.toExactByteArray().length);
    }
}
