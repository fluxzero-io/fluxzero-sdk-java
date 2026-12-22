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

import io.fluxzero.common.api.Data;
import io.fluxzero.common.api.Metadata;
import io.fluxzero.common.api.SerializedMessage;
import io.fluxzero.common.api.tracking.ClaimSegmentResult;
import io.fluxzero.common.api.tracking.MessageBatch;
import io.fluxzero.sdk.configuration.client.LocalClient;
import io.fluxzero.sdk.tracking.ConsumerConfiguration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static io.fluxzero.common.Guarantee.STORED;
import static io.fluxzero.common.MessageType.CUSTOM;
import static io.fluxzero.common.MessageType.EVENT;
import static io.fluxzero.common.MessageType.RESULT;
import static io.fluxzero.common.api.tracking.SegmentRange.MAX_SEGMENT;
import static io.fluxzero.sdk.tracking.IndexUtils.indexFromTimestamp;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LocalTrackingClientTest {

    private static final int[] FULL_SEGMENT = new int[]{0, MAX_SEGMENT};

    @Test
    @Timeout(10)
    void filtersRepliesUsingTheOwningClientId() {
        LocalClient client = new LocalClient(Duration.ofMinutes(5)) {
            @Override
            public String id() {
                return "worker";
            }
        };
        try {
            var own = message("own");
            own.setTarget(client.id());
            var foreign = message("foreign");
            foreign.setTarget("other-worker");
            var direct = message("direct");
            direct.setTarget("reply-tracker");
            var broadcast = message("broadcast");
            client.getGatewayClient(RESULT).append(STORED, own, foreign, direct, broadcast).join();

            var config = ConsumerConfiguration.builder().name("replies").filterMessageTarget(true)
                    .ignoreSegment(true).clientControlledIndex(true).build();
            var batch = client.getTrackingClient(RESULT).readAndWait("reply-tracker", -1L, config);

            assertEquals(List.of(own, direct, broadcast), batch.getMessages());
        } finally {
            client.shutDown();
        }
    }

    @Test
    void configuredInitialPositionLagIncludesRecentMessagesForNewConsumer() {
        try (LocalTrackingClient client = new LocalTrackingClient(
                CUSTOM, "lagged", Duration.ofMinutes(5), Duration.ofSeconds(10))) {
            SerializedMessage earlierMessage = message("earlier");
            earlierMessage.setIndex(indexFromTimestamp(Instant.now().minusSeconds(5)));
            client.append(STORED, earlierMessage).join();

            assertEquals(1, read(client, "new-consumer").getSize());
        }
    }

    @Test
    void rejectsInvalidInitialPositionLagImmediately() {
        assertThrows(IllegalArgumentException.class,
                     () -> new LocalTrackingClient(CUSTOM, null, Duration.ofMinutes(5), Duration.ofSeconds(-1)));
        assertThrows(IllegalArgumentException.class,
                     () -> new LocalTrackingClient(CUSTOM, null, Duration.ofMinutes(5), null));
    }

    @Test
    @Timeout(10)
    void truncateClearsMessagesPositionsAndAllowsTrackingToContinue() throws Exception {
        try (LocalTrackingClient client = new LocalTrackingClient(CUSTOM, "orders", Duration.ofMinutes(5))) {
            client.append(STORED, message("before-1"), message("before-2")).join();

            MessageBatch beforeTruncate = read(client, "consumer");
            assertEquals(2, beforeTruncate.getSize());
            client.storePosition("consumer", beforeTruncate.getSegment(), beforeTruncate.getLastIndex()).join();
            assertFalse(client.getPosition("consumer").isNew(FULL_SEGMENT));

            client.truncate(STORED).join();

            assertTrue(client.readFromIndex(0, 10).isEmpty());
            assertTrue(client.getPosition("consumer").isNew(FULL_SEGMENT));

            client.append(STORED, message("after")).join();

            MessageBatch afterTruncate = read(client, "consumer");
            assertEquals(1, afterTruncate.getSize());
            client.storePosition("consumer", afterTruncate.getSegment(), afterTruncate.getLastIndex()).join();
            assertFalse(client.getPosition("consumer").isNew(FULL_SEGMENT));
        }
    }

    @Test
    @Timeout(10)
    void truncateDisconnectsActiveWaitingTracker() throws Exception {
        try (LocalTrackingClient client = new LocalTrackingClient(CUSTOM, "live", Duration.ofMinutes(5))) {
            CompletableFuture<MessageBatch> waitingBatch = client.read(
                    "tracker", null, config("consumer").toBuilder()
                            .maxWaitDuration(Duration.ofSeconds(30)).build());
            // Local reads register with the tracking strategy before read() returns.
            assertFalse(waitingBatch.isDone());

            client.truncate(STORED).join();

            MessageBatch finalBatch = waitingBatch.get(2, TimeUnit.SECONDS);
            assertEquals(0, finalBatch.getSize());
            assertArrayEquals(new int[]{0, 0}, finalBatch.getSegment());
            assertTrue(finalBatch.isCaughtUp());

            client.append(STORED, message("after")).join();
            assertEquals(1, read(client, "consumer").getSize());
        }
    }

    @Test
    @Timeout(10)
    void truncateWorksForStandardMessageTypes() throws Exception {
        try (LocalTrackingClient client = new LocalTrackingClient(EVENT, null, Duration.ofMinutes(5))) {
            client.append(STORED, message("before")).join();
            MessageBatch beforeTruncate = read(client, "consumer");
            assertEquals(1, beforeTruncate.getSize());
            client.storePosition("consumer", beforeTruncate.getSegment(), beforeTruncate.getLastIndex()).join();

            client.truncate(STORED).join();

            assertTrue(client.readFromIndex(0, 10).isEmpty());
            assertTrue(client.getPosition("consumer").isNew(FULL_SEGMENT));
        }
    }

    @Test
    @Timeout(10)
    void cachedTrackerWaitsUntilMaxWaitWhenAnchorIsCached() throws Exception {
        try (CountingLocalTrackingClient delegate = new CountingLocalTrackingClient(
                CUSTOM, "cached", Duration.ofMinutes(5))) {
            try (TestCachingTrackingClient client = new TestCachingTrackingClient(delegate)) {
                SerializedMessage anchor = message("anchor");
                delegate.append(STORED, anchor).join();
                client.cache(anchor);

                long startedAt = System.nanoTime();
                CompletableFuture<MessageBatch> waitingBatch = client.read(
                        "cached-tracker", anchor.getIndex(), config("cached-consumer").toBuilder()
                                .maxWaitDuration(Duration.ofMillis(250)).build());
                CompletableFuture<Long> completedAt = waitingBatch.thenApply(ignored -> System.nanoTime());

                MessageBatch finalBatch = waitingBatch.get(2, TimeUnit.SECONDS);
                // The wait loop rounds down to milliseconds; the test thread itself may resume after the deadline.
                assertTrue(completedAt.get(2, TimeUnit.SECONDS) - startedAt >= Duration.ofMillis(249).toNanos(),
                           "An empty cached read must not complete before its max-wait deadline");
                assertEquals(0, finalBatch.getSize());
                assertTrue(finalBatch.isCaughtUp());
                assertEquals(0, delegate.cachedTrackerReadCalls.get());
            }
        }
    }

    @Test
    @Timeout(10)
    void cachedTrackerReturnsImmediatelyWithoutDelegateReadWhenMaxWaitIsZero() throws Exception {
        try (CountingLocalTrackingClient delegate = new CountingLocalTrackingClient(
                CUSTOM, "cached-zero", Duration.ofMinutes(5))) {
            try (TestCachingTrackingClient client = new TestCachingTrackingClient(delegate)) {
                SerializedMessage anchor = message("anchor");
                delegate.append(STORED, anchor).join();
                client.cache(anchor);

                MessageBatch batch = client.read(
                        "cached-tracker", anchor.getIndex(), config("cached-zero-consumer").toBuilder()
                                .maxWaitDuration(Duration.ZERO).build()).get(2, TimeUnit.SECONDS);

                assertEquals(0, batch.getSize());
                assertTrue(batch.isCaughtUp());
                assertEquals(0, delegate.cachedTrackerReadCalls.get());
            }
        }
    }

    @Test
    @Timeout(10)
    void cachedTrackerReturnsImmediatelyWhenZeroMaxWaitClaimHasNoSegment() throws Exception {
        try (CountingLocalTrackingClient delegate = new CountingLocalTrackingClient(
                CUSTOM, "cached-zero-claim", Duration.ofMinutes(5))) {
            try (TestCachingTrackingClient client = new TestCachingTrackingClient(delegate)) {
                SerializedMessage anchor = message("anchor");
                delegate.append(STORED, anchor).join();
                client.cache(anchor);
                delegate.claimSegment("segment-owner", anchor.getIndex(),
                                      config("cached-zero-consumer")).get(2, TimeUnit.SECONDS);

                MessageBatch batch = client.read(
                        "cached-tracker", anchor.getIndex(), config("cached-zero-consumer").toBuilder()
                                .maxWaitDuration(Duration.ZERO).build()).get(2, TimeUnit.SECONDS);

                assertEquals(0, batch.getSize());
                assertTrue(batch.isCaughtUp());
                assertArrayEquals(new int[]{0, 0}, batch.getSegment());
                assertEquals(0, delegate.cachedTrackerReadCalls.get());
            }
        }
    }

    @Test
    @Timeout(10)
    void cachedTrackerWaitsForCacheUpdateBeforeDelegateFallback() throws Exception {
        try (CountingLocalTrackingClient delegate = new CountingLocalTrackingClient(
                CUSTOM, "cached-update", Duration.ofMinutes(5))) {
            try (TestCachingTrackingClient client = new TestCachingTrackingClient(delegate)) {
                SerializedMessage anchor = message("anchor");
                delegate.append(STORED, anchor).join();
                client.cache(anchor);

                CompletableFuture<MessageBatch> waitingBatch = client.read(
                        "cached-tracker", anchor.getIndex(), config("cached-update-consumer").toBuilder()
                                .maxWaitDuration(Duration.ofSeconds(5)).build());

                SerializedMessage next = message("next");
                assertTrue(client.cachedWaitStarted.await(2, TimeUnit.SECONDS));
                assertFalse(waitingBatch.isDone());
                delegate.append(STORED, next).join();
                client.cache(next);

                MessageBatch batch = waitingBatch.get(2, TimeUnit.SECONDS);
                assertEquals(List.of(next), batch.getMessages());
                assertEquals(0, delegate.cachedTrackerReadCalls.get());
            }
        }
    }

    @Test
    @Timeout(10)
    void cachedTrackerCoalescesAnUpdateArrivingBeforeItAcquiresTheWaitMonitor() throws Exception {
        try (CacheFillerBlockingLocalTrackingClient delegate = new CacheFillerBlockingLocalTrackingClient(
                CUSTOM, "cached-before-wait", Duration.ofMinutes(5))) {
            SerializedMessage anchor = message("anchor");
            SerializedMessage next = message("next");
            delegate.append(STORED, anchor, next).join();
            AtomicBoolean insideWait = new AtomicBoolean();
            AtomicBoolean injected = new AtomicBoolean();
            try (TestCachingTrackingClient client = new TestCachingTrackingClient(delegate) {
                @Override
                protected MessageBatch doWaitForCachedBatch(ConsumerConfiguration config, long minIndex,
                                                            ClaimSegmentResult claim, Instant deadline)
                        throws InterruptedException {
                    insideWait.set(true);
                    return super.doWaitForCachedBatch(config, minIndex, claim, deadline);
                }

                @Override
                protected MessageBatch getMessageBatch(ConsumerConfiguration config, long minIndex,
                                                       ClaimSegmentResult claim) {
                    MessageBatch batch = super.getMessageBatch(config, minIndex, claim);
                    if (insideWait.get() && batch.isEmpty() && injected.compareAndSet(false, true)) {
                        cacheNewMessages(List.of(next));
                    }
                    return batch;
                }
            }) {
                client.cache(anchor);
                MessageBatch batch = client.read(
                        "cached-tracker", anchor.getIndex(), config("cached-before-wait-consumer").toBuilder()
                                .maxWaitDuration(Duration.ofSeconds(5)).build()).get(2, TimeUnit.SECONDS);

                assertTrue(injected.get());
                assertEquals(List.of(next), batch.getMessages());
                assertEquals(0, delegate.cachedTrackerReadCalls.get());
            }
        }
    }

    @Test
    @Timeout(10)
    void cachedTrackerUsesDelegateWhenAnchorIsNotCachedYet() throws Exception {
        try (CacheFillerBlockingLocalTrackingClient delegate = new CacheFillerBlockingLocalTrackingClient(
                CUSTOM, "cached-anchor-update", Duration.ofMinutes(5))) {
            try (TestCachingTrackingClient client = new TestCachingTrackingClient(delegate)) {
                SerializedMessage anchor = message("anchor");
                delegate.append(STORED, anchor).join();

                CompletableFuture<MessageBatch> waitingBatch = client.read(
                        "cached-tracker", anchor.getIndex(), config("cached-anchor-update-consumer").toBuilder()
                                .maxWaitDuration(Duration.ofSeconds(5)).build());

                SerializedMessage next = message("next");
                assertTrue(delegate.cachedTrackerReadStarted.await(1, TimeUnit.SECONDS));
                delegate.append(STORED, next).join();

                MessageBatch batch = waitingBatch.get(2, TimeUnit.SECONDS);
                assertEquals(List.of(next), batch.getMessages());
                assertEquals(1, delegate.cachedTrackerReadCalls.get());
            }
        }
    }

    @Test
    @Timeout(10)
    void cachedTrackerDeliversAllCachedMessagesAcrossBatches() throws Exception {
        try (LocalTrackingClient delegate = new LocalTrackingClient(CUSTOM, "cached-many", Duration.ofMinutes(5))) {
            try (TestCachingTrackingClient client = new TestCachingTrackingClient(delegate, 10_000)) {
                SerializedMessage[] messages = java.util.stream.IntStream.range(0, 5_000)
                        .mapToObj(i -> message("message-" + i))
                        .toArray(SerializedMessage[]::new);
                delegate.append(STORED, messages).join();
                client.cache(messages);

                ConsumerConfiguration config = config("cached-many-consumer").toBuilder()
                        .maxFetchSize(256)
                        .maxWaitDuration(Duration.ZERO)
                        .build();
                String trackerId = "cached-many-tracker";
                Long lastIndex = null;
                int consumed = 0;
                for (int i = 0; i < 100 && consumed < messages.length; i++) {
                    MessageBatch batch = client.read(trackerId, lastIndex, config).get(2, TimeUnit.SECONDS);
                    if (!batch.isEmpty()) {
                        consumed += batch.getSize();
                        lastIndex = batch.getLastIndex();
                        client.storePosition(config.getName(), batch.getSegment(), batch.getLastIndex()).join();
                    }
                }

                assertEquals(messages.length, consumed);
            }
        }
    }

    @Test
    @Timeout(15)
    void cachedTrackerCompletesManyLiveConsumers() throws Exception {
        int consumerCount = 20;
        int messageCount = 2_000;
        CountDownLatch latch = new CountDownLatch(consumerCount * messageCount);
        CountDownLatch waitingConsumers = new CountDownLatch(consumerCount);
        List<Set<String>> received = java.util.stream.IntStream.range(0, consumerCount)
                .<Set<String>>mapToObj(i -> ConcurrentHashMap.newKeySet()).toList();
        AtomicInteger duplicates = new AtomicInteger();
        Set<String> registeredConsumers = ConcurrentHashMap.newKeySet();
        try (LocalTrackingClient delegate = new LocalTrackingClient(CUSTOM, "cached-live", Duration.ofMinutes(5)) {
            @Override
            public CompletableFuture<MessageBatch> read(String trackerId, Long lastIndex, ConsumerConfiguration config) {
                var result = super.read(trackerId, lastIndex, config);
                if (config.getName().startsWith("cached-live-consumer-") && registeredConsumers.add(config.getName())) {
                    waitingConsumers.countDown();
                }
                return result;
            }
        }) {
            try (CachingTrackingClient client = new CachingTrackingClient(delegate, 20_000)) {
                List<io.fluxzero.common.Registration> registrations = java.util.stream.IntStream.range(
                                0, consumerCount)
                        .mapToObj(i -> DefaultTracker.start(
                                messages -> messages.forEach(message -> {
                                    if (received.get(i).add(message.getMessageId())) {
                                        latch.countDown();
                                    } else {
                                        duplicates.incrementAndGet();
                                    }
                                }),
                                config("cached-live-consumer-" + i).toBuilder()
                                        .maxFetchSize(128)
                                        .maxWaitDuration(Duration.ofSeconds(2))
                                        .exclusive(false)
                                        .minIndex(-1L)
                                        .build(),
                                client))
                        .toList();
                try {
                    assertTrue(waitingConsumers.await(2, TimeUnit.SECONDS));
                    SerializedMessage[] messages = java.util.stream.IntStream.range(0, messageCount)
                            .mapToObj(i -> message("live-message-" + i))
                            .toArray(SerializedMessage[]::new);
                    delegate.append(STORED, messages).join();

                    Set<String> expected = java.util.Arrays.stream(messages).map(SerializedMessage::getMessageId)
                            .collect(java.util.stream.Collectors.toSet());
                    assertTrue(latch.await(10, TimeUnit.SECONDS), () -> java.util.stream.IntStream.range(0, consumerCount)
                            .filter(i -> received.get(i).size() != messageCount)
                            .mapToObj(i -> "consumer " + i + " missing "
                                    + expected.stream().filter(id -> !received.get(i).contains(id)).toList()
                                    + "; position=" + delegate.getPosition("cached-live-consumer-" + i))
                            .collect(java.util.stream.Collectors.joining("\n")));
                    // Joining every handler closes the observation window before exact-once assertions.
                    registrations.forEach(io.fluxzero.common.Registration::cancel);
                    received.forEach(ids -> assertEquals(expected, ids));
                    assertEquals(0, duplicates.get(), "Every consumer must receive each message exactly once");
                } finally {
                    registrations.forEach(io.fluxzero.common.Registration::cancel);
                }
            }
        }
    }

    private static MessageBatch read(LocalTrackingClient client, String consumer) {
        return client.readAndWait("tracker-" + UUID.randomUUID(), null, config(consumer));
    }

    private static ConsumerConfiguration config(String consumer) {
        return ConsumerConfiguration.builder().name(consumer).build();
    }

    private static SerializedMessage message(String value) {
        return new SerializedMessage(new Data<>(value.getBytes(UTF_8), String.class.getName(), 0, "text/plain"),
                                     Metadata.empty(), value + "-" + UUID.randomUUID(),
                                     Instant.now().toEpochMilli());
    }

    private static void countDown(CountDownLatch latch, int count) {
        for (int i = 0; i < count; i++) {
            latch.countDown();
        }
    }

    private static class TestCachingTrackingClient extends CachingTrackingClient {
        private final CountDownLatch cachedWaitStarted = new CountDownLatch(1);

        @Override
        protected CompletableFuture<MessageBatch> waitForCachedBatch(ConsumerConfiguration config, long minIndex,
                                                                     ClaimSegmentResult claim, Instant deadline) {
            var result = super.waitForCachedBatch(config, minIndex, claim, deadline);
            cachedWaitStarted.countDown();
            return result;
        }

        private TestCachingTrackingClient(TrackingClient delegate) {
            super(delegate, 10);
        }

        private TestCachingTrackingClient(TrackingClient delegate, int maxCacheSize) {
            super(delegate, maxCacheSize);
        }

        private void cache(SerializedMessage... messages) {
            cacheNewMessages(List.of(messages));
        }
    }

    private static class CountingLocalTrackingClient extends LocalTrackingClient {
        final AtomicInteger cachedTrackerReadCalls = new AtomicInteger();
        final CountDownLatch cachedTrackerReadStarted = new CountDownLatch(1);

        CountingLocalTrackingClient(io.fluxzero.common.MessageType messageType, String topic,
                                    Duration messageExpiration) {
            super(messageType, topic, messageExpiration);
        }

        @Override
        public CompletableFuture<MessageBatch> read(String trackerId, Long lastIndex, ConsumerConfiguration config) {
            if ("cached-tracker".equals(trackerId)) {
                cachedTrackerReadCalls.incrementAndGet();
                cachedTrackerReadStarted.countDown();
            }
            return super.read(trackerId, lastIndex, config);
        }
    }

    private static class CacheFillerBlockingLocalTrackingClient extends CountingLocalTrackingClient {
        private final CompletableFuture<MessageBatch> cacheFillerBatch = new CompletableFuture<>();

        CacheFillerBlockingLocalTrackingClient(io.fluxzero.common.MessageType messageType, String topic,
                                               Duration messageExpiration) {
            super(messageType, topic, messageExpiration);
        }

        @Override
        public CompletableFuture<MessageBatch> read(String trackerId, Long lastIndex, ConsumerConfiguration config) {
            if (!"cached-tracker".equals(trackerId)) {
                return cacheFillerBatch;
            }
            return super.read(trackerId, lastIndex, config);
        }

        @Override
        public void close() {
            cacheFillerBatch.cancel(true);
            super.close();
        }
    }
}
