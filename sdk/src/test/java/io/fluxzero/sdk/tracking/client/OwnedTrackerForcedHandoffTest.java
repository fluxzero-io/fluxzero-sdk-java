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
 */

package io.fluxzero.sdk.tracking.client;

import io.fluxzero.common.Guarantee;
import io.fluxzero.common.MessageType;
import io.fluxzero.common.api.Metadata;
import io.fluxzero.common.api.SerializedMessage;
import io.fluxzero.sdk.common.serialization.jackson.JacksonSerializer;
import io.fluxzero.sdk.configuration.DefaultFluxzero;
import io.fluxzero.sdk.configuration.ShutdownOutcome;
import io.fluxzero.sdk.configuration.client.LocalClient;
import io.fluxzero.sdk.tracking.ConsumerConfiguration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

class OwnedTrackerForcedHandoffTest {
    @Test
    @Timeout(20)
    void replacementCanReadBeforeAbandonedProcessingFinishesOnAnOpenTransport() throws Exception {
        var app = DefaultFluxzero.builder().shutdownTimeout(Duration.ZERO).disableShutdownHook()
                .makeApplicationInstance(false).disableKeepalive().disableScheduledCommandHandler()
                .disableApplicationLifecycleMetrics().disableCacheEvictionMetrics().disableTrackingMetrics()
                .build(LocalClient.newInstance(null));
        var transport = spy(new LocalTrackingClient(MessageType.EVENT, null, Duration.ofMinutes(1)));
        var processing = new CompletableFuture<Void>();
        var entered = new CountDownLatch(1);
        var forceReleased = new CompletableFuture<Void>();
        var finallyReleased = new CompletableFuture<Void>();
        var releases = new AtomicInteger();
        var config = ConsumerConfiguration.builder().name("force-handoff").threads(1).singleTracker(true)
                .trackerIdFactory(client -> "abandoned").minIndex(0L).maxFetchBytes(1024 * 1024)
                .maxWaitDuration(Duration.ofSeconds(5)).build();
        transport.resetPosition(config.getName(), 0L, Guarantee.STORED).join();
        var event = new SerializedMessage(new JacksonSerializer().serialize("event"), Metadata.empty(),
                                          "external-pending", System.currentTimeMillis());
        event.setSegment(0);
        transport.append(Guarantee.STORED, event).join();
        doAnswer(invocation -> {
            int attempt = releases.incrementAndGet();
            @SuppressWarnings("unchecked")
            var released = (CompletableFuture<Void>) invocation.callRealMethod();
            released.whenComplete((ignored, failure) -> {
                var completion = attempt == 1 ? forceReleased : finallyReleased;
                if (failure == null) { completion.complete(null); }
                else { completion.completeExceptionally(failure); }
            });
            return released;
        }).when(transport).disconnectTerminatedTracker(eq(config.getName()), eq("abandoned"), eq(Guarantee.STORED));
        var registration = DefaultTracker.startAsync(messages -> {
            assertEquals(List.of("external-pending"), messages.stream().map(SerializedMessage::getMessageId).toList());
            entered.countDown();
            return processing;
        }, config, transport, app);
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            var position = transport.getPosition(config.getName());
            assertEquals(ShutdownOutcome.Result.TIMED_OUT,
                         app.shutdown().toCompletableFuture().get(5, TimeUnit.SECONDS).result());
            forceReleased.get(5, TimeUnit.SECONDS);
            assertFalse(processing.isDone());
            verify(transport, never()).close();
            var replay = transport.read("replacement", null, config).get(5, TimeUnit.SECONDS);
            assertEquals(List.of("external-pending"), replay.getMessages().stream()
                    .map(SerializedMessage::getMessageId).toList());
            assertEquals(position, transport.getPosition(config.getName()));
            processing.complete(null);
            finallyReleased.get(5, TimeUnit.SECONDS);
            assertEquals(position, transport.getPosition(config.getName()), "Abandoned processing cannot acknowledge");
            verify(transport, never()).close();
        } finally {
            processing.complete(null);
            registration.cancel();
            app.close(true);
            transport.disconnectTerminatedTracker(config.getName(), "replacement", Guarantee.STORED).join();
            transport.close();
        }
    }
}
