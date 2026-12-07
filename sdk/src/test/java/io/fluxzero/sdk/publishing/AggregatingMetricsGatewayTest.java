/*
 * Copyright (c) Fluxzero IP or its affiliates. All Rights Reserved.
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

package io.fluxzero.sdk.publishing;

import io.fluxzero.common.Guarantee;
import io.fluxzero.common.MessageType;
import io.fluxzero.common.api.Metadata;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.common.Message;
import io.fluxzero.sdk.configuration.DefaultFluxzero;
import io.fluxzero.sdk.configuration.client.LocalClient;
import io.fluxzero.sdk.tracking.metrics.*;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class AggregatingMetricsGatewayTest {
    final MetricsGateway delegate = mock(MetricsGateway.class);
    final BlockingQueue<ConsumerMetricsSummary> published = new LinkedBlockingQueue<>();
    final CompletableFuture<Void> delivery = new CompletableFuture<>();
    final Fluxzero app = DefaultFluxzero.builder().disableTrackingMetrics().disableAutomaticTracking()
            .disableApplicationLifecycleMetrics().disableCacheEvictionMetrics().disableScheduledCommandHandler()
            .disableKeepalive().disableShutdownHook().build(LocalClient.newInstance(null));
    final AggregatingMetricsGateway gateway = new AggregatingMetricsGateway(delegate, Duration.ofMinutes(1), false,
                                                                           Clock.systemUTC());

    AggregatingMetricsGatewayTest() {
        when(delegate.publish(any(), any(), any())).thenAnswer(call -> {
            if (call.getArgument(0) instanceof ConsumerMetricsSummary s) published.add(s);
            return delivery;
        });
    }

    @AfterEach void close() { gateway.close(); app.close(); }

    @Test void aggregatesOnlyExistingMetricsConsumerObservations() throws Exception {
        gateway.publish(new Message(batch("metrics", 3), Metadata.of("private", "not-retained")));
        gateway.publish(new HandleMessageEvent("metrics", "Handler", 1L, MessageType.METRICS, null,
                                               "Payload", false, 20, false));
        gateway.publish(new CompleteMessageEvent("metrics", "Handler", 1L, MessageType.METRICS, null,
                                                 "Payload", true, 80));
        verifyNoInteractions(delegate);
        gateway.publishSnapshot(app);
        var result = take();
        assertEquals(1, result.batches()); assertEquals(3, result.batchMessages());
        assertEquals(10, result.batchDurationNanos()); assertEquals(1, result.handlerInvocations());
        assertEquals(1, result.asyncStarted()); assertEquals(1, result.asyncCompleted());
        assertEquals(1, result.asyncFailures()); assertEquals(80, result.asyncDurationNanos());
        verify(delegate).publish(eq(result), eq(Metadata.empty()), eq(Guarantee.SENT));
    }

    @Test void otherMetricsAndExplicitGuaranteesRetainDelegateSemantics() {
        var metadata = Metadata.of("example", "value");
        assertSame(delivery, gateway.publish("custom", metadata, Guarantee.STORED));
        var normalBatch = new ProcessBatchEvent("events", "id", MessageType.EVENT, null,
                                               new int[]{0,128}, 1L, 2, 10);
        assertSame(delivery, gateway.publish(normalBatch, metadata, Guarantee.NONE));
        assertSame(delivery, gateway.publish(batch("metrics", 2), metadata, Guarantee.STORED));
        gateway.publishSnapshot(app);
        assertTrue(published.isEmpty());
        verify(delegate).publish("custom", metadata, Guarantee.STORED);
        verify(delegate).publish(normalBatch, metadata, Guarantee.NONE);
    }

    @Test void stalledPublicationHasNoQueueAndLaterSnapshotRetainsObservations() throws Exception {
        gateway.publish(batch("metrics", 1)); gateway.publishSnapshot(app); take();
        gateway.publish(batch("metrics", 2));
        for (int i=0;i<100;i++) gateway.publishSnapshot(app);
        verify(delegate, times(1)).publish(any(), any(), any());
        delivery.complete(null);
        var result = nextSnapshot(); assertEquals(2, result.batches()); assertEquals(3, result.batchMessages());
    }

    @Test void observingSummaryProcessingDoesNotPublishRecursively() throws Exception {
        gateway.publish(batch("metrics", 1)); gateway.publishSnapshot(app); take();
        gateway.publish(batch("metrics", 1));
        verify(delegate, times(1)).publish(any(), any(), any());
        delivery.complete(null);
        assertEquals(2, nextSnapshot().batches());
    }

    @Test void failedPublicationDoesNotLoseCumulativeCounts() throws Exception {
        gateway.publish(batch("metrics", 1)); gateway.publishSnapshot(app); take();
        delivery.completeExceptionally(new IllegalStateException("test failure"));
        assertEquals(1, nextSnapshot().batches());
    }

    @Test void namespaceViewsShareCollectionButPublishToTheirOwnNamespace() throws Exception {
        var other = mock(MetricsGateway.class);
        when(delegate.forNamespace("other")).thenReturn(other);
        when(other.publish(any(), any(), any())).thenAnswer(call -> {
            published.add(call.getArgument(0)); return delivery;
        });
        gateway.forNamespace("other").publish(batch("consumer", 4));
        gateway.publishSnapshot(app);
        assertEquals("other", take().namespace());
        verify(other).publish(any(ConsumerMetricsSummary.class), eq(Metadata.empty()), eq(Guarantee.SENT));
        verify(delegate, never()).publish(any(),any(),any());
    }

    @Test void cardinalityAndConcurrentUpdatesAreBounded() throws Exception {
        try (var pool = Executors.newFixedThreadPool(4)) {
            List<Future<?>> tasks = new ArrayList<>();
            for(int t=0;t<4;t++) tasks.add(pool.submit(()->{
                for(int i=0;i<1000;i++) gateway.publish(batch("same",1));
            }));
            for(var task:tasks) task.get(5,TimeUnit.SECONDS);
        }
        for(int i=0;i<300;i++) gateway.publish(batch("extra-"+i,1));
        gateway.publishSnapshot(app);
        var same=take(); assertEquals(4000,same.batchMessages()); assertEquals(45,same.droppedObservations());
        for(int i=1;i<AggregatingMetricsGateway.MAX_CONSUMERS;i++) take();
        assertTrue(published.isEmpty());
    }

    @Test void closingStopsCollectionAndPublication() {
        gateway.publish(batch("metrics",1)); gateway.close();
        gateway.publish(batch("metrics",1)); gateway.publishSnapshot(app);
        verifyNoInteractions(delegate);
    }

    @Test void intervalIsValidated() {
        assertEquals(Duration.ofMinutes(1),AggregatingMetricsGateway.interval(k->null));
        assertThrows(IllegalArgumentException.class,()->AggregatingMetricsGateway.interval(k->"PT0S"));
        assertThrows(IllegalArgumentException.class,()->AggregatingMetricsGateway.interval(k->"PT0.5S"));
    }

    @Test
    void builderIsOptInAndDisablingTrackingMetricsTakesPrecedence() {
        assertFalse(app.metricsGateway() instanceof AggregatingMetricsGateway);
        var builder = DefaultFluxzero.builder().disableTrackingMetrics().disableAutomaticTracking()
                .disableApplicationLifecycleMetrics().disableKeepalive().disableShutdownHook()
                .replacePropertySource(ignored -> key -> key.equals(AggregatingMetricsGateway.ENABLED_PROPERTY)
                        ? "true" : null);
        try (var disabled = builder.build(LocalClient.newInstance(null))) {
            assertFalse(disabled.metricsGateway() instanceof AggregatingMetricsGateway);
        }
    }

    @Test
    void scheduledSnapshotsRescheduleAndShutdownCancelsThem() throws Exception {
        var scheduler = mock(io.fluxzero.common.TaskScheduler.class);
        var application = mock(Fluxzero.class);
        var cancellation = mock(io.fluxzero.common.Registration.class);
        var tasks = new LinkedBlockingQueue<io.fluxzero.common.ThrowingRunnable>();
        when(application.taskScheduler()).thenReturn(scheduler);
        when(scheduler.schedule(eq(Duration.ofMinutes(1)), any())).thenAnswer(call -> {
            tasks.add(call.getArgument(1));
            return cancellation;
        });
        gateway.start(application);
        gateway.start(application);
        assertEquals(1, tasks.size());
        tasks.remove().run(); // No observations yet: no publication.
        assertEquals(1, tasks.size());
        var shutdown = org.mockito.ArgumentCaptor.forClass(Runnable.class);
        verify(application).beforeShutdown(shutdown.capture());
        shutdown.getValue().run();
        verify(cancellation).cancel();
        tasks.remove().run();
        assertTrue(tasks.isEmpty());
        verifyNoInteractions(delegate);
    }

    @Test
    void existingMonitorsObserveAnActualMetricsConsumer() throws Exception {
        @io.fluxzero.sdk.tracking.Consumer(name = "metrics-sink")
        class Sink {
            @io.fluxzero.sdk.tracking.handling.HandleMetrics
            void handle(String value) { }
        }
        class SummarySink {
            @io.fluxzero.sdk.tracking.handling.HandleMetrics
            @io.fluxzero.sdk.tracking.handling.LocalHandler
            void handle(ConsumerMetricsSummary summary) { published.add(summary); }
        }
        var builder = DefaultFluxzero.builder().replacePropertySource(ignored -> key ->
                key.equals(AggregatingMetricsGateway.ENABLED_PROPERTY) ? "true" : null);
        var fixture = io.fluxzero.sdk.test.TestFixture.createAsync(builder, new Sink());
        try {
            fixture.getFluxzero().metricsGateway().registerHandler(new SummarySink());
            fixture.givenMetrics("first", "second");
            var metrics = (AggregatingMetricsGateway) fixture.getFluxzero().metricsGateway();
            metrics.publishSnapshot(fixture.getFluxzero());
            var summary = take();
            assertEquals("metrics-sink", summary.consumer());
            assertEquals(2, summary.handlerInvocations());
            assertEquals(2, summary.batchMessages());
            assertTrue(summary.batches() >= 1);
        } finally {
            fixture.getFluxzero().close();
        }
    }

    @Test
    @org.junit.jupiter.api.parallel.ResourceLock(org.junit.jupiter.api.parallel.Resources.SYSTEM_OUT)
    void stdoutContinuesWhileNetworkDeliveryIsPending() throws Exception {
        var output = new java.io.ByteArrayOutputStream();
        var original = System.out;
        try (var collector = new AggregatingMetricsGateway(delegate, Duration.ofMinutes(1), true, Clock.systemUTC());
             var stream = new java.io.PrintStream(output, true, java.nio.charset.StandardCharsets.UTF_8)) {
            System.setOut(stream);
            collector.publish(batch("metrics", 1));
            collector.publishSnapshot(app);
            take();
            collector.publish(batch("metrics", 2));
            collector.publishSnapshot(app);
            var lines = output.toString(java.nio.charset.StandardCharsets.UTF_8).lines()
                    .filter(line -> line.startsWith("{") && line.contains("\"batchDurationNanos\""))
                    .toList();
            assertEquals(2, lines.size());
            var latest = io.fluxzero.common.serialization.JsonUtils.fromJson(lines.getLast(),
                                                                            ConsumerMetricsSummary.class);
            assertEquals(3, latest.batchMessages());
            verify(delegate, times(1)).publish(any(), any(), any());
        } finally {
            System.setOut(original);
        }
    }

    ConsumerMetricsSummary nextSnapshot() throws Exception {
        // Model subsequent timer ticks while the previous asynchronous round completes.
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        do {
            gateway.publishSnapshot(app);
            var result = published.poll(10, TimeUnit.MILLISECONDS);
            if (result != null) return result;
        } while (System.nanoTime() < deadline);
        throw new AssertionError("No subsequent summary published");
    }

    ConsumerMetricsSummary take() throws Exception {
        var result=published.poll(5,TimeUnit.SECONDS); assertNotNull(result); return result;
    }
    static ProcessBatchEvent batch(String consumer,int size) {
        return new ProcessBatchEvent(consumer,"tracker",MessageType.METRICS,null,new int[]{0,128},1L,size,10);
    }
}
