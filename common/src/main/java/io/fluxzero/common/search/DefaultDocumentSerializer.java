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

package io.fluxzero.common.search;

import io.fluxzero.common.api.Data;
import io.fluxzero.common.api.Metadata;
import io.fluxzero.common.search.Document.Entry;
import io.fluxzero.common.search.Document.Path;
import io.fluxzero.common.serialization.MessagePackIO;
import io.fluxzero.common.serialization.compression.CompressionAlgorithm;
import lombok.SneakyThrows;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Default serializer for {@link Document} instances in the Fluxzero Runtime.
 * <p>
 * This serializer uses the <a href="https://msgpack.org/">MessagePack</a> binary format to efficiently encode and decode documents
 * for storage or transport. It supports compression and is version-aware, allowing for future extension of the format.
 *
 * <h2>Serialization Format</h2>
 * The current (version 0) serialization includes:
 * <ul>
 *   <li>{@code int} format version (currently {@code 0})</li>
 *   <li>{@code String} document ID</li>
 *   <li>{@code Instant} timestamp (as epoch millis)</li>
 *   <li>{@code Instant} end timestamp (as epoch millis)</li>
 *   <li>{@code String} collection name</li>
 *   <li>{@code List<Entry>} entries and their associated {@code List<Path>}</li>
 * </ul>
 *
 * <p>
 * Compression is applied to the final byte output using {@link CompressionAlgorithm#ZSTD} and marked with the format
 * {@code document} via {@link Data#DOCUMENT_FORMAT}. Readers accept ZSTD and historical LZ4 envelopes; LZ4 decoding
 * uses the bounds-checked Java implementation.
 *
 * @see Document
 * @see Data
 */
public enum DefaultDocumentSerializer {
    INSTANCE;

    private static final int currentVersion = 0;
    private static final byte[] metadataPrefix = JacksonInverter.METADATA_PATH_PREFIX.getBytes(StandardCharsets.UTF_8);
    private static final List<Path> metadataOnly = List.of(new Path(JacksonInverter.METADATA_PATH_PREFIX));

    /**
     * Serializes the given {@link Document} into a compressed binary {@link Data} container.
     *
     * @param document the document to serialize
     * @return the serialized form of the document
     * @throws IllegalArgumentException if the document cannot be serialized
     */
    public Data<byte[]> serialize(Document document) {
        return serialize(document, CompressionAlgorithm.ZSTD);
    }

    /** Serializes a document using an explicit envelope, for compatibility-sensitive protocol data. */
    public Data<byte[]> serialize(Document document, CompressionAlgorithm compression) {
        try (MessagePackIO.Writer packer = new MessagePackIO.Writer()) {
            Map<Entry, List<Path>> map = document.getEntries();
            packer.packInt(currentVersion).packString(document.getId());
            packTimestamp(document.getTimestamp(), packer);
            packTimestamp(document.getEnd(), packer);
            packer.packString(document.getCollection()).packArrayHeader(map.size());
            for (Map.Entry<Entry, List<Path>> e : map.entrySet()) {
                packer.packByte(e.getKey().getType().serialize());
                packer.packString(e.getKey().getValue());
                List<Path> keys = e.getValue();
                packer.packArrayHeader(keys.size());
                for (Path key : keys) {
                    packer.packString(key.getValue());
                }
            }
            return new Data<>(
                    compression.compress(packer.toByteArray()),
                    document.getType(), document.getRevision(), Data.DOCUMENT_FORMAT);
        } catch (Exception e) {
            throw new IllegalArgumentException("Could not serialize document", e);
        }
    }

    /**
     * Deserializes a {@link Data} blob containing a compressed, binary {@link Document}.
     * The data must be in the correct format and contain a supported version.
     *
     * @param document the data to deserialize
     * @return the reconstructed {@link Document} entries
     * @throws IllegalArgumentException if the data cannot be parsed or is invalid
     */
    public Map<Entry, List<Path>> deserialize(Data<byte[]> document) {
        return deserialize(document, false);
    }

    /* Payload conversion ignores metadata. Keep a sentinel for metadata-only entries: an empty path list denotes
       a scalar root, and duplicate entries must still replace earlier payload paths in their original map position. */
    Map<Entry, List<Path>> deserializePayload(Data<byte[]> document) {
        return deserialize(document, true);
    }

    private Map<Entry, List<Path>> deserialize(Data<byte[]> document, boolean payloadOnly) {
        if (!canDeserialize(document)) {
            throw new IllegalArgumentException("Unsupported data format: " + document.getFormat());
        }
        try {
            return deserializeEntries(CompressionAlgorithm.LZ4.decompress(document.getValue()), payloadOnly);
        } catch (Exception e) {
            throw new IllegalArgumentException("Could not deserialize document", e);
        }
    }

    /**
     * Reads metadata without constructing payload entries for documents that have no metadata. The complete
     * document is still validated. Documents with metadata reuse the ordinary parser on the same decompressed
     * buffer, preserving its entry ordering and duplicate-entry semantics. No decode cache is retained.
     *
     * @param document the encoded document
     * @return its stored metadata, or empty metadata when no metadata paths are present
     * @throws IllegalArgumentException if the format is unsupported or the document cannot be parsed
     */
    public Metadata deserializeMetadata(Data<byte[]> document) {
        if (!canDeserialize(document)) {
            throw new IllegalArgumentException("Unsupported data format: " + document.getFormat());
        }
        Map<Entry, List<Path>> entries;
        try {
            byte[] bytes = CompressionAlgorithm.LZ4.decompress(document.getValue());
            if (!containsMetadata(bytes)) {
                return Metadata.empty();
            }
            entries = deserializeEntries(bytes, false);
        } catch (Exception e) {
            throw new IllegalArgumentException("Could not deserialize document", e);
        }
        return JacksonInverter.extractMetadata(entries);
    }

    private boolean containsMetadata(byte[] bytes) throws Exception {
        try (MessagePackIO.Reader unpacker = newDocumentUnpacker(bytes)) {
            unpackHeader(unpacker);
            int size = unpacker.unpackArrayHeader();
            for (int i = 0; i < size; i++) {
                Document.EntryType.deserialize(unpacker.unpackByte());
                unpacker.skipString(); // validate framing even when the value has no metadata paths
                int keysCount = unpacker.unpackArrayHeader();
                for (int j = 0; j < keysCount; j++) {
                    String path = unpacker.unpackString();
                    if (JacksonInverter.isMetadataPath(path)
                        && !path.equals(JacksonInverter.METADATA_PATH_PREFIX)) {
                        return true; // the ordinary parser validates the remaining document
                    }
                }
            }
            return false;
        }
    }

    private Map<Entry, List<Path>> deserializeEntries(byte[] bytes, boolean payloadOnly) throws Exception {
        try (MessagePackIO.Reader unpacker = newDocumentUnpacker(bytes)) {
            unpackHeader(unpacker);
            Map<Entry, List<Path>> map = new LinkedHashMap<>();
            int size = unpacker.unpackArrayHeader();
            for (int i = 0; i < size; i++) {
                Entry value = new Entry(Document.EntryType.deserialize(unpacker.unpackByte()), unpacker.unpackString());
                int keysCount = unpacker.unpackArrayHeader();
                List<Path> keys = payloadOnly ? null : new ArrayList<>(keysCount);
                for (int j = 0; j < keysCount; j++) {
                    if (payloadOnly) {
                        int length = unpacker.unpackBinaryHeader();
                        int offset = unpacker.position();
                        unpacker.skipPayload(length); // Validate the complete path before examining its bytes.
                        if (isMetadataPath(bytes, offset, length)) {
                            continue;
                        }
                        if (keys == null) {
                            keys = new ArrayList<>(keysCount);
                        }
                        keys.add(new Path(new String(bytes, offset, length, StandardCharsets.UTF_8)));
                    } else {
                        keys.add(new Path(unpacker.unpackString()));
                    }
                }
                map.put(value, keys == null ? keysCount == 0 ? List.of() : metadataOnly : keys);
            }
            return map;
        }
    }

    private static boolean isMetadataPath(byte[] bytes, int offset, int length) {
        if (length < metadataPrefix.length || length > metadataPrefix.length
                                             && bytes[offset + metadataPrefix.length] != '/') {
            return false;
        }
        for (int i = 0; i < metadataPrefix.length; i++) {
            if (bytes[offset + i] != metadataPrefix[i]) {
                return false;
            }
        }
        return true;
    }

    private static void unpackHeader(MessagePackIO.Reader unpacker) throws Exception {
        int version = unpacker.unpackInt();
        if (version != 0) {
            throw new IllegalArgumentException("Unsupported document revision: " + version);
        }
        unpacker.skipString(); //id
        unpackTimestamp(unpacker); //timestamp
        unpackTimestamp(unpacker); //end
        unpacker.skipString(); //collection
    }

    private static MessagePackIO.Reader newDocumentUnpacker(byte[] bytes) {
        return new MessagePackIO.Reader(bytes);
    }

    /**
     * Checks whether the given {@link Data} object is in a format that this serializer can deserialize.
     *
     * @param data the data blob
     * @return {@code true} if the format is {@code document}, {@code false} otherwise
     */
    public boolean canDeserialize(Data<byte[]> data) {
        return Data.DOCUMENT_FORMAT.equals(data.getFormat());
    }

    /**
     * Writes a timestamp into the MessagePack stream, using {@code packLong(epochMillis)} or {@code packNil()} if null.
     */
    @SneakyThrows
    private static void packTimestamp(Instant value, MessagePackIO.Writer packer) {
        if (value == null) {
            packer.packNil();
        } else {
            packer.packLong(value.toEpochMilli());
        }
    }

    /**
     * Reads an optional timestamp from the MessagePack stream.
     *
     * @param unpacker the unpacker instance
     * @return the unpacked {@link Instant}, or {@code null} if the field is missing
     */
    @SneakyThrows
    private static Instant unpackTimestamp(MessagePackIO.Reader unpacker) {
        if (unpacker.tryUnpackNil()) {
            return null;
        } else {
            return Instant.ofEpochMilli(unpacker.unpackLong());
        }
    }

    /**
     * Reads an optional long value from the MessagePack stream.
     *
     * @param unpacker the unpacker instance
     * @return the unpacked long value, or {@code null} if the field is missing
     */
    @SneakyThrows
    private static Long unpackLong(MessagePackIO.Reader unpacker) {
        if (unpacker.tryUnpackNil()) {
            return null;
        } else {
            return unpacker.unpackLong();
        }
    }
}
