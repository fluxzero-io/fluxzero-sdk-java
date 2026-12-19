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

package io.fluxzero.proxy;

import io.fluxzero.common.MessageType;
import io.fluxzero.common.api.SerializedMessage;
import io.fluxzero.common.serialization.compression.CompressionAlgorithm;
import io.fluxzero.proxy.ForwardProxyConsumer.Dispatch;
import io.fluxzero.proxy.ForwardProxyConsumer.RetryLimits;
import io.fluxzero.sdk.configuration.client.Client;
import io.fluxzero.sdk.publishing.client.GatewayClient;
import io.fluxzero.sdk.tracking.IndexUtils;
import io.fluxzero.sdk.web.WebRequestSettings;
import io.fluxzero.sdk.web.WebResponse;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

import static io.fluxzero.common.Guarantee.STORED;
import static io.fluxzero.proxy.ForwardProxyConsumerTest.httpResponse;
import static io.fluxzero.proxy.ForwardProxyConsumerTest.mockForwardingClient;
import static io.fluxzero.proxy.ForwardProxyConsumerTest.serializedRequest;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.concurrent.CompletableFuture.completedFuture;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

@SuppressWarnings("unchecked")
class ForwardRetryTest {
    private final HttpClient http = mock(HttpClient.class);
    private final RetryLimits limits = new RetryLimits(true, Duration.ofSeconds(10), 1);
    private final List<Duration> waits = new ArrayList<>();
    private final CompletableFuture<Void> timer = new CompletableFuture<>();
    private final WebRequestSettings settings = WebRequestSettings.builder().maxRetries(2)
            .retryableStatusCodes(Set.of(429, 503)).retryDelay(Duration.ofMillis(70)).build();
    private final List<SerializedMessage> responses = new ArrayList<>();
    private final Client client = mockForwardingClient();
    private final GatewayClient requests = client.getGatewayClient(MessageType.WEBREQUEST);
    private final GatewayClient results = client.getGatewayClient(MessageType.WEBRESPONSE);

    private ForwardProxyConsumer consumer(RetryLimits policy, HttpResponse<byte[]>... replies) {
        if (replies.length > 0) {
            var send = when(http.sendAsync(any(), any(HttpResponse.BodyHandler.class)));
            for (var reply : replies) {
                send = send.thenReturn(completedFuture(reply));
            }
        }
        when(results.append(eq(STORED), any(SerializedMessage.class))).thenAnswer(call -> {
            responses.add(call.getArgument(1));
            return completedFuture(null);
        });
        return consumer(policy, delay -> {
            waits.add(delay);
            return timer;
        });
    }

    private ForwardProxyConsumer consumer(RetryLimits policy, Function<Duration, CompletableFuture<Void>> delay) {
        var dispatch = new Dispatch(new AtomicBoolean(), 2, ForwardProxyConsumer.DEFAULT_MAX_OUTSTANDING_REQUESTS,
                                    Duration.ZERO, ForwardProxyConsumer.configuredMaxConcurrentPerOrigin(), delay, policy);
        return new ForwardProxyConsumer(client, settings.getConsumer(), 0L, true, false, http, dispatch);
    }

    private SerializedMessage request(int id, WebRequestSettings options) {
        var request = serializedRequest("request-" + id, options);
        request.setRequestId(id);
        request.setSegment(id);
        return request;
    }

    private HttpResponse<byte[]> busy(int status, String seconds) {
        var response = httpResponse(status, "busy");
        when(response.headers()).thenReturn(HttpHeaders.of(Map.of("Retry-After", List.of(seconds)), (k, v) -> true));
        return response;
    }

    private void verifyAttempts(int count) {
        verify(http, times(count)).sendAsync(any(), any(HttpResponse.BodyHandler.class));
    }

    private void assertBusy(SerializedMessage result, int status, String seconds) {
        assertEquals(status, WebResponse.getStatusCode(result.getMetadata()));
        assertEquals(List.of(seconds), WebResponse.getHeaders(result.getMetadata()).get("Retry-After"));
        assertArrayEquals("busy".getBytes(UTF_8), result.getData().getValue());
    }

    @Test
    void configuredLimitsScaleWithTheNumberOfExecutionSlots() {
        var defaults = ForwardProxyConsumer.configuredRetryLimits(16);
        assertFalse(defaults.enabled());
        assertEquals(8, defaults.permits().availablePermits());
        assertEquals(Duration.ofSeconds(30), defaults.maxWait());
        assertThrows(IllegalArgumentException.class, () -> new RetryLimits(true, Duration.ZERO, -1));
        assertThrows(IllegalArgumentException.class, () -> new RetryLimits(true, Duration.ofMillis(-1), 1));
    }

    @Test
    void proxyRetryHonorsEachResponseWithinTheOriginalDeadline() {
        var busy = httpResponse(429, "busy");
        when(busy.headers()).thenReturn(HttpHeaders.of(Map.of("retry-after", List.of("10")), (k, v) -> true));
        byte[] encoded = CompressionAlgorithm.GZIP.compress("unavailable".getBytes(UTF_8));
        var unavailable = httpResponse(503, "unavailable");
        when(unavailable.headers()).thenReturn(HttpHeaders.of(
                Map.of("Retry-After", List.of("60"), "Content-Encoding", List.of("gzip")), (k, v) -> true));
        when(unavailable.body()).thenReturn(encoded);
        var consumer = consumer(new RetryLimits(true, Duration.ofMinutes(2), 1), busy, unavailable);
        var options = settings.toBuilder().retryDelay(Duration.ofSeconds(1)).retryJitter(true)
                .timeout(Duration.ofSeconds(60)).build();
        timer.complete(null);

        consumer.handle(serializedRequest("busy", options), URI.create("https://example.com/busy"), options);

        assertEquals(List.of(Duration.ofSeconds(10)), waits);
        assertEquals(1, responses.size());
        var result = responses.getFirst();
        assertEquals(503, WebResponse.getStatusCode(result.getMetadata()));
        var headers = WebResponse.getHeaders(result.getMetadata());
        assertEquals(List.of("60"), headers.get("Retry-After"));
        assertEquals(List.of("gzip"), headers.get("Content-Encoding"));
        assertArrayEquals(encoded, result.getData().getValue());
    }

    @Test
    void proxyAlsoBoundsLocalBackoffWithoutARetryAfterHeader() {
        var consumer = consumer(new RetryLimits(true, Duration.ofSeconds(30), 1), httpResponse(503, "busy"));
        consumer.accept(List.of(request(1, settings.toBuilder().timeout(Duration.ofMinutes(1))
                .retryDelay(Duration.ofSeconds(40)).build())));
        assertTrue(waits.isEmpty());
        assertEquals(503, WebResponse.getStatusCode(responses.getFirst().getMetadata()));
        verifyAttempts(1);
    }

    @Test
    void cappedLocalWaitAlsoAppliesToTransportErrors() {
        var consumer = consumer(new RetryLimits(true, Duration.ZERO, 1));
        when(http.sendAsync(any(), any(HttpResponse.BodyHandler.class)))
                .thenReturn(CompletableFuture.failedFuture(new IOException("unavailable")));
        consumer.accept(List.of(request(1, settings)));
        assertTrue(waits.isEmpty());
        assertEquals(502, WebResponse.getStatusCode(responses.getFirst().getMetadata()));
        verifyAttempts(1);
    }

    @Test
    void compatibilityModeUsesLocalDelayEvenWithAHeaderBeyondTheDeadline() {
        var consumer = consumer(new RetryLimits(false, Duration.ZERO, 0), busy(503, "86400"), httpResponse(200, "ok"));
        consumer.accept(List.of(request(1, settings)));
        assertEquals(List.of(settings.getRetryDelay()), waits);
        timer.complete(null);
        consumer.awaitActiveRequests();
        assertEquals(200, WebResponse.getStatusCode(responses.getFirst().getMetadata()));
    }

    @Test
    void zeroRetriesPreservesTheOriginalResponseRegardlessOfTheHeader() {
        var consumer = consumer(limits, busy(429, "86400"));
        consumer.accept(List.of(request(1, settings.toBuilder().maxRetries(0).build())));
        assertBusy(responses.getFirst(), 429, "86400");
        assertTrue(waits.isEmpty());
        verifyAttempts(1);
    }

    @Test
    void cumulativeWaitLimitRejectsTheNextDelayAndReleasesCapacity() {
        var consumer = consumer(limits, busy(429, "6"), busy(503, "5"));
        consumer.accept(List.of(request(1, settings)));
        timer.complete(null);
        consumer.awaitActiveRequests();
        assertEquals(List.of(Duration.ofSeconds(6)), waits);
        assertBusy(responses.getFirst(), 503, "5");
        assertEquals(1, limits.permits().availablePermits());
        verifyAttempts(2);
    }

    @Test
    void fullWaitBudgetReturnsTheNewResponseAndLeavesTheFirstTimerAlone() {
        var busy = busy(503, "10");
        var consumer = consumer(limits, busy, busy, httpResponse(200, "ok"));
        consumer.accept(List.of(request(1, settings), request(2, settings)));
        assertEquals(List.of(Duration.ofSeconds(10)), waits);
        assertFalse(timer.isDone());
        assertEquals(2, responses.getFirst().getRequestId());
        assertBusy(responses.getFirst(), 503, "10");
        timer.complete(null);
        consumer.awaitActiveRequests();
        assertEquals(1, responses.getLast().getRequestId());
        assertEquals(200, WebResponse.getStatusCode(responses.getLast().getMetadata()));
        assertEquals(1, limits.permits().availablePermits());
    }

    @Test
    void anEarlierDeadlineInTheSameSegmentFinishesTheWaitWithoutAnEarlyRetry() {
        var consumer = consumer(limits, busy(503, "10"), httpResponse(200, "ok"));
        var next = request(2, settings.toBuilder().timeout(Duration.ofSeconds(3)).build());
        next.setSegment(1);
        consumer.accept(List.of(request(1, settings)));
        assertFalse(timer.isDone());
        consumer.accept(List.of(next));
        assertTrue(timer.isCancelled());
        consumer.awaitActiveRequests();
        assertEquals(List.of(1, 2), responses.stream().map(SerializedMessage::getRequestId).toList());
        assertBusy(responses.getFirst(), 503, "10");
        assertEquals(200, WebResponse.getStatusCode(responses.getLast().getMetadata()));
        verifyAttempts(2);
    }

    @Test
    void cancellingAWaitKeepsTheTrackerFreeWhileResponseStorageBlocks() throws Exception {
        var consumer = consumer(limits, busy(503, "10"), httpResponse(200, "ok"));
        var storing = new CompletableFuture<Void>();
        var release = new CompletableFuture<Void>();
        var independent = new CompletableFuture<SerializedMessage>();
        doAnswer(call -> {
            SerializedMessage result = call.getArgument(1);
            if (result.getRequestId() == 1) {
                storing.complete(null);
                release.join(); // A reconnect can block append itself before it returns a future.
            } else if (result.getRequestId() == 3) {
                independent.complete(result);
            }
            return completedFuture(null);
        }).when(results).append(eq(STORED), any(SerializedMessage.class));

        consumer.accept(List.of(request(1, settings)));
        var next = request(2, settings.toBuilder().timeout(Duration.ofSeconds(3)).build());
        next.setSegment(1);
        var batch = List.of(next, request(3, settings));
        var tracker = CompletableFuture.runAsync(() -> consumer.accept(batch));
        try {
            storing.get(5, SECONDS);
            assertEquals(200, WebResponse.getStatusCode(independent.get(5, SECONDS).getMetadata()));
            verifyAttempts(2);
        } finally {
            release.complete(null);
            tracker.get(5, SECONDS);
            timer.cancel(false);
            consumer.awaitActiveRequests();
        }
        verifyAttempts(3);
    }

    @Test
    void anExpiredSuccessorCannotCancelAnEligibleRetry() {
        var consumer = consumer(limits, busy(429, "10"), httpResponse(200, "ok"));
        var expired = request(2, settings);
        expired.setSegment(1);
        expired.setIndex(IndexUtils.indexFromTimestamp(Instant.now().minusSeconds(90)));
        consumer.accept(List.of(request(1, settings), expired));
        assertFalse(timer.isDone());
        timer.complete(null);
        consumer.awaitActiveRequests();
        assertEquals(List.of(200, 504), responses.stream()
                .map(r -> WebResponse.getStatusCode(r.getMetadata())).toList());
    }

    @Test
    void forcedStopDuringTimerRegistrationRetainsTheResponse() {
        var ref = new AtomicReference<ForwardProxyConsumer>();
        var consumer = consumer(limits, delay -> {
            ref.get().forceActiveRequests();
            return timer;
        });
        ref.set(consumer);
        var busy = busy(429, "10");
        when(http.sendAsync(any(), any(HttpResponse.BodyHandler.class))).thenReturn(completedFuture(busy));
        consumer.accept(List.of(request(1, settings)));
        consumer.awaitActiveRequests();
        var result = ArgumentCaptor.forClass(SerializedMessage.class);
        verify(results).append(eq(STORED), result.capture());
        assertBusy(result.getValue(), 429, "10");
        assertTrue(timer.isCancelled());
        assertEquals(1, limits.permits().availablePermits());
        verifyNoInteractions(requests);
    }

    @Test
    void forcedStopPublishesTheLastHttpResponseOnlyOnce() {
        var consumer = consumer(limits, busy(429, "10"));
        consumer.accept(List.of(request(1, settings)));
        consumer.forceActiveRequests();
        assertTrue(timer.isCancelled());
        assertFalse(timer.complete(null));
        consumer.awaitActiveRequests();
        assertEquals(1, responses.size());
        assertBusy(responses.getFirst(), 429, "10");
        assertEquals(1, limits.permits().availablePermits());
        verifyNoInteractions(requests);
        verifyAttempts(1);
    }

    @Test
    void lateStorageAcknowledgementDoesNotRepeatTheHandoff() throws Exception {
        var consumer = consumer(limits, busy(503, "10"));
        var publication = new CompletableFuture<Void>();
        doReturn(publication).when(results).append(eq(STORED), any(SerializedMessage.class));
        var original = request(1, settings);
        consumer.accept(List.of(original));
        consumer.forceActiveRequests();

        // Withhold the storage acknowledgement until the proxy has finished handing off the request.
        try {
            CompletableFuture.runAsync(consumer::awaitActiveRequests).get(5, SECONDS);
            var requeued = ArgumentCaptor.forClass(SerializedMessage.class);
            verify(requests).append(eq(STORED), requeued.capture());
            assertEquals(original.getMessageId(), requeued.getValue().getMessageId());
            assertFalse(publication.isDone());
        } finally {
            publication.complete(null);
        }
        var result = ArgumentCaptor.forClass(SerializedMessage.class);
        verify(results).append(eq(STORED), result.capture());
        assertBusy(result.getValue(), 503, "10");
        verifyNoMoreInteractions(requests);
        verifyAttempts(1);
    }

    @Test
    void failedShutdownPublicationFallsBackToOneOrderedHandoff() {
        var consumer = consumer(limits, busy(503, "10"));
        var publication = new CompletableFuture<Void>();
        doReturn(publication).when(results).append(eq(STORED), any(SerializedMessage.class));
        var first = request(1, settings);
        var second = request(2, settings);
        second.setSegment(1);
        second.setIndex(first.getIndex() + 1);
        consumer.accept(List.of(first, second));
        consumer.forceActiveRequests();
        verifyNoInteractions(requests);
        publication.completeExceptionally(new IllegalStateException("store failed"));
        consumer.awaitActiveRequests();
        var batch = ArgumentCaptor.forClass(SerializedMessage[].class);
        verify(requests).append(eq(STORED), batch.capture());
        assertEquals(List.of(1, 2), Arrays.stream(batch.getValue()).map(SerializedMessage::getRequestId).toList());
        verifyAttempts(1);
    }
}
