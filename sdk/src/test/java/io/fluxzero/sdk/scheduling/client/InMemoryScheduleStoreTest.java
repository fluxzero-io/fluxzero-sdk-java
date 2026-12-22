/*
 * Copyright (c) Fluxzero IP B.V. or its affiliates. All Rights Reserved.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package io.fluxzero.sdk.scheduling.client;

import io.fluxzero.common.api.Data;
import io.fluxzero.common.api.Metadata;
import io.fluxzero.common.api.SerializedMessage;
import io.fluxzero.common.api.scheduling.SerializedSchedule;
import io.fluxzero.sdk.common.serialization.Serializer;
import io.fluxzero.sdk.persisting.eventsourcing.client.InMemoryEventStore;
import io.fluxzero.sdk.scheduling.Schedule;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static io.fluxzero.common.Guarantee.STORED;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class InMemoryScheduleStoreTest {

    private static final Instant NOW = Instant.parse("2026-08-24T12:00:00Z");

    @Test
    void asynchronousParentBindingPreservesCallerContext() throws Exception {
        ThreadLocal<String> context = io.fluxzero.sdk.common.ThreadLocalContext.create();
        var bound = new CompletableFuture<Map<String, Long>>();
        var store = new InMemoryScheduleStore() {
            @Override public CompletableFuture<Map<String, Long>> bindScheduleParents(List<String> ids) {
                return bound;
            }
            @Override public CompletableFuture<Void> scheduleBoundToParents(
                    io.fluxzero.common.Guarantee guarantee, Map<String, Long> parents, SerializedSchedule... messages) {
                assertEquals("caller", context.get());
                return CompletableFuture.completedFuture(null);
            }
        };
        context.set("caller");
        var completion = store.scheduleWithParents(STORED, List.of("parent"), schedule("s", "m", false));
        context.remove();
        Thread worker = Thread.ofVirtual().start(() -> {
            bound.complete(Map.of("token", -1L));
            assertNull(context.get(), "Caller context must not leak onto the result worker");
        });
        completion.get(2, TimeUnit.SECONDS);
        worker.join();
    }

    @Test
    void invokesMonitorsAfterAtomicallyStoringScheduleAndReleasingStoreLock() {
        InMemoryScheduleStore store = new InMemoryScheduleStore(
                Duration.ofMinutes(5), Clock.fixed(NOW, ZoneOffset.UTC));
        store.setRetentionTime(null);
        AtomicBoolean invoked = new AtomicBoolean();
        store.registerMonitor(messages -> {
            assertFalse(Thread.holdsLock(store));
            assertEquals("message-1", store.getSchedule("schedule").getMessage().getMessageId());
            invoked.set(true);
        });

        store.schedule(STORED, schedule("schedule", "message-1", false)).join();

        assertTrue(invoked.get());
    }

    @Test
    void preservesIfAbsentReplacementAndCancellationSemantics() {
        InMemoryScheduleStore store = new InMemoryScheduleStore(
                Duration.ofMinutes(5), Clock.fixed(NOW, ZoneOffset.UTC));
        store.setRetentionTime(null);

        store.schedule(STORED, schedule("schedule", "original", false)).join();
        store.schedule(STORED, schedule("schedule", "ignored", true)).join();
        assertEquals("original", store.getSchedule("schedule").getMessage().getMessageId());

        store.schedule(STORED, schedule("schedule", "replacement", false)).join();
        assertEquals("replacement", store.getSchedule("schedule").getMessage().getMessageId());

        store.cancelSchedule("schedule", STORED).join();
        assertNull(store.getSchedule("schedule"));
    }

    @Test
    void replacementAndExpiryKeepIdsAtTheSameMillisecondIndependent() {
        var clock = Clock.fixed(Instant.now(), ZoneOffset.UTC);
        try (var store = new InMemoryScheduleStore(null, clock)) {
            Instant due = clock.instant().plusSeconds(60);
            var first = schedule("a", "first", true, due);
            var second = schedule("b", "second", true, due);
            var replacement = schedule("a", "replacement", false, due);
            store.schedule(STORED, first, second, replacement).join();
            store.schedule(STORED, first).join();
            assertEquals("replacement", store.getSchedule("a").getMessage().getMessageId());
            assertEquals(List.of("replacement", "second"), store.getBatch(null, 10, true, true).stream()
                    .map(SerializedMessage::getMessageId).toList());

            store.setClock(Clock.offset(clock, Duration.ofMinutes(2)));
            store.setRetentionTime(Duration.ofMinutes(1));
            store.schedule(STORED, schedule("c", "later", false, due.plusSeconds(60))).join();
            store.setRetentionTime(null);
            assertFalse(store.hasSchedule("a"));
            assertFalse(store.hasSchedule("b"));
            assertEquals("later", store.getSchedule("c").getMessage().getMessageId());

            store.schedule(STORED, schedule("a", "again", true, due)).join();
            assertEquals("again", store.getSchedule("a").getMessage().getMessageId());
            store.setRetentionTime(Duration.ZERO);
            store.schedule(STORED).join();
            assertFalse(store.hasSchedule("a"));
            assertFalse(store.hasSchedule("c"));

            store.setRetentionTime(null);
            store.schedule(STORED, first).join();
            assertTrue(store.hasSchedule("a"));
            store.truncate();
            assertNull(store.getSchedule("a"));
        }
    }

    @Test
    void staleParentCannotCancelAnOrdinaryReplacementDuringIndexAssignment() {
        try (var store = new InMemoryScheduleStore(null, Clock.fixed(NOW, ZoneOffset.UTC));
             var models = new InMemoryEventStore() {
                 @Override
                 public boolean validScheduleParentBindings(Map<String, Long> bindings) {
                     return true;
                 }

                 @Override
                 public long scheduleParentEpoch(String id) {
                     return 1L;
                 }
             }) {
            store.configureParents(models, ignored -> {});
            var message = new SerializedMessage(new Data<>(new byte[0], "test", 0), Metadata.empty(),
                                                "original", NOW.toEpochMilli()) {
                @Override
                public void setIndex(Long index) {
                    super.setIndex(index);
                    store.schedule(STORED, schedule("a", "replacement", false)).join();
                }
            };
            var original = new SerializedSchedule("a", NOW.plusSeconds(30).toEpochMilli(), message, false);
            store.scheduleBoundToParents(STORED, Map.of("parent", 0L), original).join();
            assertEquals("replacement", store.getSchedule("a").getMessage().getMessageId());
            assertEquals(1, store.getBatch(null, 10, true, true).size());
        }
    }

    @Test
    void lookupReflectsChangesToTheLiveViewInASubclass() {
        try (var store = new InMemoryScheduleStore(null, Clock.fixed(NOW, ZoneOffset.UTC)) {
            @Override
            protected List<Schedule> asList(Map<Long, String> schedules, Serializer serializer) {
                schedules.clear();
                return List.of();
            }
        }) {
            store.schedule(STORED, schedule("a", "first", false)).join();
            store.getFutureSchedules(null);
            assertFalse(store.hasSchedule("a"));
            store.schedule(STORED, schedule("a", "again", true)).join();
            assertEquals("again", store.getSchedule("a").getMessage().getMessageId());
        }
    }

    @ParameterizedTest
    @CsvSource({"false,false", "false,true", "true,false", "true,true"})
    void repeatedIdsInOneBatchFollowSubmissionOrder(boolean firstIfAbsent, boolean secondIfAbsent) {
        var clock = Clock.fixed(NOW, ZoneOffset.UTC);
        try (var batch = new InMemoryScheduleStore(null, clock);
             var sequential = new InMemoryScheduleStore(null, clock)) {
            sequential.schedule(STORED, schedule("id", "first", firstIfAbsent)).join();
            sequential.schedule(STORED, schedule("id", "second", secondIfAbsent, NOW.plusSeconds(90))).join();
            batch.schedule(STORED, schedule("id", "first", firstIfAbsent),
                           schedule("id", "second", secondIfAbsent, NOW.plusSeconds(90))).join();
            String expected = sequential.getSchedule("id").getMessage().getMessageId();
            assertEquals(secondIfAbsent ? "first" : "second", expected);
            assertEquals(expected, batch.getSchedule("id").getMessage().getMessageId());
            assertEquals(sequential.getSchedule("id").getTimestamp(), batch.getSchedule("id").getTimestamp());
        }
    }

    private static SerializedSchedule schedule(String scheduleId, String messageId, boolean ifAbsent) {
        return schedule(scheduleId, messageId, ifAbsent, NOW.plusSeconds(60));
    }

    private static SerializedSchedule schedule(String scheduleId, String messageId, boolean ifAbsent, Instant due) {
        SerializedMessage message = new SerializedMessage(
                new Data<>(messageId.getBytes(UTF_8), String.class.getName(), 0, "text/plain"),
                Metadata.empty(), messageId, NOW.toEpochMilli());
        return new SerializedSchedule(scheduleId, due.toEpochMilli(), message, ifAbsent);
    }
}
