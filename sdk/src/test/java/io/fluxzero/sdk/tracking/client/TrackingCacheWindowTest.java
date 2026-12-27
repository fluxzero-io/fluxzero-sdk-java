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

package io.fluxzero.sdk.tracking.client;

import io.fluxzero.common.Guarantee;
import io.fluxzero.common.TestTask;
import io.fluxzero.common.api.Data;
import io.fluxzero.common.api.Metadata;
import io.fluxzero.common.api.SerializedMessage;
import io.fluxzero.common.api.tracking.ClaimSegmentResult;
import io.fluxzero.common.api.tracking.MessageBatch;
import io.fluxzero.sdk.tracking.ConsumerConfiguration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicInteger;

import static io.fluxzero.common.Guarantee.STORED;
import static io.fluxzero.common.MessageType.EVENT;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.*;

@Timeout(5)
class TrackingCacheWindowTest {
    private static final ConsumerConfiguration config = ConsumerConfiguration.builder()
            .name("reader").maxWaitDuration(Duration.ZERO).build();

    private static final Duration timeout = Duration.ofSeconds(2);
    private static final ConsumerConfiguration blocking = config.toBuilder().maxWaitDuration(Duration.ofSeconds(30)).build();

    @Test
    void concurrentColdReadsShareSpaceUntilTheCacheCanServeThem() throws Exception {
        var requests = new ConcurrentHashMap<String, ConsumerConfiguration>();
        try (var source = new Source() {
            @Override
            public CompletableFuture<MessageBatch> read(String trackerId, Long lastIndex, ConsumerConfiguration config) {
                if ("unavailable".equals(trackerId)) {
                    throw lombok.Lombok.sneakyThrow(new IOException("read failed before a future was returned"));
                }
                requests.put(config.getName(), config);
                return super.read(trackerId, lastIndex, config);
            }
        }; var client = new CachingTrackingClient(source, 16_384)) {
            long limit = Runtime.getRuntime().maxMemory();
            var reader = blocking.toBuilder().maxFetchSize(16_384).maxFetchBytes(limit).build();
            var small = client.read("small", null, reader.toBuilder().name("small").maxFetchBytes(512).build());
            var first = client.read("reader", null, reader);
            assertTrue(source.filling.await(2, SECONDS));
            assertFalse(first.isDone());
            var second = client.read("second", null, reader.toBuilder().name("second").build());
            var unlimited = client.read("unlimited", null, reader.toBuilder().name("unlimited").maxFetchBytes(0).build());
            var anchor = message("anchor");
            source.append(STORED, anchor).join();
            for (var read : List.of(first, second, small, unlimited)) {
                assertEquals(List.of(anchor), read.get(2, SECONDS).getMessages());
            }
            source.awaitFilled(anchor);
            assertEquals(limit, requests.get("reader").effectiveMaxFetchBytes());
            long shared = requests.get("second").effectiveMaxFetchBytes();
            assertTrue(shared > 0 && shared < limit);
            assertEquals(512, requests.get("small").effectiveMaxFetchBytes());
            assertEquals(0, requests.get("unlimited").effectiveMaxFetchBytes());
            var filler = requests.get(CachingTrackingClient.class.getSimpleName());
            assertEquals(8_191, filler.getMaxFetchSize());
            var next = message("next");
            source.append(STORED, next).join();
            source.awaitFilled(next);
            assertEquals(List.of(next), client.readAndWait("reader", anchor.getIndex(), reader).getMessages());
            assertEquals(1, source.reads.get());
            assertThrows(IOException.class, () -> client.read("unavailable", null, reader));
            client.read("late", null, config.toBuilder().name("late").maxFetchBytes(limit).build()).join();
            assertEquals(limit, requests.get("late").effectiveMaxFetchBytes());
        }
    }

    @Test
    void blockingReadWaitsOnCallerAndFallsBackAfterEviction() throws Exception {
        try (var source = new Source(); var client = new CachingTrackingClient(source, 2)) {
            var anchor = start(client, source);
            var first = message("first");
            var second = message("second");
            var third = message("third");
            try (var reading = new TestTask(() -> {
                var batch = client.readAndWait("reader", anchor.getIndex(), blocking);
                assertEquals(List.of(first, second, third), batch.getMessages());
                assertEquals(third.getIndex(), batch.getLastIndex());
            }, client::close)) {
                reading.awaitBlockedIn(CachingTrackingClient.class, "doWaitForCachedBatch", timeout);
                source.append(STORED, first, second, third).join();
                reading.awaitCompletion(timeout);
                assertEquals(1, source.reads.get());
            }
        }
    }

    @Test
    void terminalDisconnectCancelsOnlyTheMatchingBlockingRead() throws Exception {
        try (var source = new Source(); var client = new CachingTrackingClient(source, 4)) {
            var anchor = start(client, source);
            var next = message("next");
            var other = blocking.toBuilder().name("other").build();
            try (var reading = new TestTask(() -> {
                var failure = assertThrows(ExecutionException.class,
                        () -> client.readAndWait("reader", anchor.getIndex(), blocking));
                assertInstanceOf(CancellationException.class, failure.getCause());
                assertFalse(Thread.currentThread().isInterrupted());
            }, client::close);
                 var remaining = new TestTask(() -> assertEquals(List.of(next),
                         client.readAndWait("other", anchor.getIndex(), other).getMessages()), client::close)) {
                reading.awaitBlockedIn(CachingTrackingClient.class, "doWaitForCachedBatch", timeout);
                remaining.awaitBlockedIn(CachingTrackingClient.class, "doWaitForCachedBatch", timeout);
                client.disconnectTerminatedTracker("reader", "reader", STORED).get(2, SECONDS);
                reading.awaitCompletion(timeout);
                source.append(STORED, next).join();
                remaining.awaitCompletion(timeout);
            }
        }
    }

    @Test
    void blockingReadUsesNewlyClaimedPositionAndDoesNotAdvanceIt() throws Exception {
        try (var source = new Source(); var client = new CachingTrackingClient(source, 2)) {
            var anchor = start(client, source);
            var required = message("required");
            var recent = message("recent");
            recent.setSegment(100);
            var last = message("last");
            source.append(STORED, required, recent, last).join();
            source.awaitFilled(last);
            source.storePosition("reader", new int[]{0, 64}, anchor.getIndex(), STORED).join();
            source.storePosition("reader", new int[]{64, 128}, recent.getIndex(), STORED).join();
            var position = source.getPosition("reader");
            var batch = client.readAndWait("reader", recent.getIndex(), blocking);
            assertArrayEquals(new int[]{0, 128}, batch.getSegment());
            assertEquals(List.of(required, last), batch.getMessages());
            assertEquals(1, source.reads.get());
            assertEquals(position, source.getPosition("reader"));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void interruptedReadKeepsOwnershipBarrierUntilRemoteWorkSettles(boolean fallback) throws Exception {
        var gate = new CompletableFuture<Void>();
        var blocked = new CountDownLatch(1);
        var disconnects = new AtomicInteger();
        try (var source = new Source() {
            @Override
            public CompletableFuture<ClaimSegmentResult> claimSegment(String id, Long index,
                                                                       ConsumerConfiguration cfg) {
                var claim = super.claimSegment(id, index, cfg);
                if (fallback) {
                    return claim;
                }
                blocked.countDown();
                return gate.thenCompose(ignored -> claim);
            }

            @Override
            public CompletableFuture<MessageBatch> read(String id, Long index, ConsumerConfiguration cfg) {
                var batch = super.read(id, index, cfg);
                if (!fallback || !id.equals("reader")) {
                    return batch;
                }
                blocked.countDown();
                return gate.thenCompose(ignored -> batch);
            }

            @Override
            public CompletableFuture<Void> disconnectTerminatedTracker(String consumer, String id, Guarantee guarantee) {
                if (id.equals("reader")) {
                    disconnects.incrementAndGet();
                }
                return super.disconnectTerminatedTracker(consumer, id, guarantee);
            }
        }; var client = new CachingTrackingClient(source, 2)) {
            var anchor = start(client, source);
            var cursor = message("cursor");
            var last = message("last");
            source.append(STORED, cursor, last).join();
            source.awaitFilled(last);
            source.storePosition("reader", new int[]{0, 128}, anchor.getIndex(), STORED).join();
            var reader = new CompletableFuture<Thread>();
            try (var reading = new TestTask(() -> {
                reader.complete(Thread.currentThread());
                assertThrows(InterruptedException.class, () -> client.readAndWait("reader", cursor.getIndex(), blocking));
            }, () -> gate.complete(null))) {
                assertTrue(blocked.await(2, SECONDS));
                reader.get(2, SECONDS).interrupt();
                reading.awaitCompletion(timeout);
                var release = client.disconnectTerminatedTracker("reader", "reader", STORED);
                assertFalse(release.isDone());
                assertEquals(1, disconnects.get());
                gate.complete(null);
                release.get(2, SECONDS);
                assertEquals(2, disconnects.get());
                assertEquals(fallback ? 1 : 0, source.reads.get());
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"cancelClaim", "cancelRead", "failRead"})
    void blockingReadPreservesAsyncFailureContract(String scenario) throws Exception {
        var cancelled = new CancellationException();
        var failed = new IllegalStateException();
        try (var source = new Source() {
            @Override
            public CompletableFuture<ClaimSegmentResult> claimSegment(String id, Long index,
                                                                       ConsumerConfiguration cfg) {
                return scenario.equals("cancelClaim") ? CompletableFuture.failedFuture(cancelled)
                        : super.claimSegment(id, index, cfg);
            }

            @Override
            public CompletableFuture<MessageBatch> read(String id, Long index, ConsumerConfiguration cfg) {
                if (!id.equals("reader")) {
                    return super.read(id, index, cfg);
                }
                if (scenario.equals("failRead")) {
                    throw failed;
                }
                return CompletableFuture.failedFuture(cancelled);
            }
        }; var client = new CachingTrackingClient(source, 1)) {
            var anchor = start(client, source);
            var cursor = message("cursor");
            source.append(STORED, cursor).join();
            source.awaitFilled(cursor);
            source.storePosition("reader", new int[]{0, 128}, anchor.getIndex(), STORED).join();
            var expected = assertThrows(ExecutionException.class,
                    () -> client.read("reader", cursor.getIndex(), blocking).get(2, SECONDS));
            var actual = assertThrows(ExecutionException.class,
                    () -> client.readAndWait("reader", cursor.getIndex(), blocking));
            assertSame(scenario.equals("failRead") ? failed : cancelled, expected.getCause());
            assertSame(expected.getCause(), actual.getCause());
        }
    }

    @Test
    void closingClientWakesBlockingRead() throws Exception {
        try (var source = new Source(); var client = new CachingTrackingClient(source, 4)) {
            var anchor = start(client, source);
            try (var reading = new TestTask(() -> {
                var failure = assertThrows(ExecutionException.class,
                        () -> client.readAndWait("reader", anchor.getIndex(), blocking));
                assertInstanceOf(CancellationException.class, failure.getCause());
            }, client::close)) {
                reading.awaitBlockedIn(CachingTrackingClient.class, "doWaitForCachedBatch", timeout);
                client.close();
                reading.awaitCompletion(timeout);
            }
        }
    }

    private static SerializedMessage start(CachingTrackingClient client, Source source) throws Exception {
        client.readAndWait("init", null, config.toBuilder().name("init").build());
        assertTrue(source.filling.await(2, SECONDS));
        var anchor = message("anchor");
        source.append(STORED, anchor).join();
        source.awaitFilled(anchor);
        return anchor;
    }

    @Test
    void returnsTheFirstAvailablePartialBatchWithoutRescanningForMore() throws Exception {
        try (var source = new Source(); var client = new Window(source, 4)) {
            var anchor = message("anchor");
            var next = message("next");
            client.startAndAppend(anchor, next);
            var batch = client.read("reader", anchor.getIndex(),
                                    config.toBuilder().maxWaitDuration(Duration.ofSeconds(3)).build()).get(2, SECONDS);
            assertEquals(List.of(next), batch.getMessages());
            assertEquals(1, client.nonEmptyScans.get());
            assertEquals(0, source.reads.get());
        }
    }

    @Test
    void evictionDuringLocalWaitReadsTheWholeIntervalFromTheDelegate() throws Exception {
        try (var source = new Source(); var client = new Window(source, 2)) {
            var anchor = message("anchor");
            client.startAndAppend(anchor);
            var pending = client.read("reader", anchor.getIndex(),
                                      config.toBuilder().maxWaitDuration(Duration.ofSeconds(3)).build());
            assertTrue(client.waiting.await(2, SECONDS));
            var first = message("first");
            var second = message("second");
            var third = message("third");
            source.append(STORED, first, second, third).join();
            var batch = pending.get(2, SECONDS);
            assertEquals(List.of(first, second, third), batch.getMessages());
            assertEquals(third.getIndex(), batch.getLastIndex());
            assertEquals(1, source.reads.get());
        }
    }

    @Test
    void newlyClaimedRangeStartingOutsideTheWindowReadsFromItsOlderPosition() throws Exception {
        try (var source = new Source(); var client = new Window(source, 2)) {
            var old = message("old");
            var required = message("required");
            var recent = message("recent");
            recent.setSegment(100);
            var last = message("last");
            client.startAndAppend(old, required, recent, last);
            source.storePosition("reader", new int[]{0, 64}, old.getIndex(), STORED).join();
            source.storePosition("reader", new int[]{64, 128}, recent.getIndex(), STORED).join();
            var batch = client.read("reader", recent.getIndex(), config).join();
            assertArrayEquals(new int[]{0, 128}, batch.getSegment());
            assertEquals(List.of(required, last), batch.getMessages());
            assertEquals(1, source.reads.get());
        }
    }

    private static SerializedMessage message(String id) {
        var message = new SerializedMessage(new Data<>(new byte[1], "event", 0, Data.JSON_FORMAT),
                                            Metadata.empty(), id, System.currentTimeMillis());
        message.setSegment(1);
        return message;
    }

    // Only observe real cache-filler updates, claims and reads. All data enters via the local gateway.
    private static class Source extends LocalTrackingClient {
        final CountDownLatch filling = new CountDownLatch(1);
        final AtomicInteger reads = new AtomicInteger();

        // The filler requests its next page only after applying the previous one.
        final LinkedBlockingQueue<Long> cursors = new LinkedBlockingQueue<>();

        void awaitFilled(SerializedMessage message) throws InterruptedException {
            Long cursor;
            do {
                cursor = cursors.poll(2, SECONDS);
                assertNotNull(cursor);
            } while (cursor < message.getIndex());
        }

        Source() {
            super(EVENT, null, Duration.ofMinutes(5));
        }

        @Override
        public CompletableFuture<MessageBatch> read(String trackerId, Long lastIndex, ConsumerConfiguration config) {
            var result = super.read(trackerId, lastIndex, config);
            if (config.clientControlledIndex()) {
                if (lastIndex != null) {
                    cursors.add(lastIndex);
                }
                filling.countDown();
            } else if (trackerId.equals("reader")) {
                reads.incrementAndGet();
            }
            return result;
        }
    }

    private static class Window extends CachingTrackingClient {
        final Source source;
        final AtomicInteger nonEmptyScans = new AtomicInteger();
        final CountDownLatch waiting = new CountDownLatch(1);
        final LinkedBlockingQueue<Long> filled = new LinkedBlockingQueue<>();

        Window(Source source, int count) {
            super(source, count);
            this.source = source;
        }

        void startAndAppend(SerializedMessage... messages) throws Exception {
            read("init", null, config.toBuilder().name("init").build()).join();
            assertTrue(source.filling.await(2, SECONDS));
            append(messages);
        }

        void append(SerializedMessage... messages) throws Exception {
            source.append(STORED, messages).join();
            for (var message : messages) {
                assertEquals(message.getIndex(), filled.poll(2, SECONDS));
            }
        }

        @Override
        protected void cacheNewMessages(List<SerializedMessage> messages) {
            super.cacheNewMessages(messages);
            messages.forEach(m -> filled.add(m.getIndex()));
        }

        @Override
        protected MessageBatch getMessageBatch(ConsumerConfiguration config, long minIndex, ClaimSegmentResult claim) {
            var result = super.getMessageBatch(config, minIndex, claim);
            if (result.isEmpty()) {
                waiting.countDown();
            } else {
                nonEmptyScans.incrementAndGet();
            }
            // A protected override may copy the batch before returning it.
            return result.withMessages(new ArrayList<>(result.getMessages()));
        }
    }
}
