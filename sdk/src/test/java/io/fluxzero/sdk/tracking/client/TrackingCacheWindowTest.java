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
import io.fluxzero.sdk.tracking.ConsumerConfiguration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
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

        Source() {
            super(EVENT, null, Duration.ofMinutes(5));
        }

        @Override
        public CompletableFuture<MessageBatch> read(String trackerId, Long lastIndex, ConsumerConfiguration config) {
            var result = super.read(trackerId, lastIndex, config);
            if (config.clientControlledIndex()) {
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
