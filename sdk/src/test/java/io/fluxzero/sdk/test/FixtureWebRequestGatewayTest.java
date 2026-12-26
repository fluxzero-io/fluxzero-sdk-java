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

package io.fluxzero.sdk.test;

import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.publishing.EventGateway;
import io.fluxzero.sdk.tracking.handling.HandleCommand;
import io.fluxzero.sdk.web.HandleGet;
import io.fluxzero.sdk.web.HandlePost;
import io.fluxzero.sdk.web.RetryPolicy;
import io.fluxzero.sdk.web.RedirectPolicy;
import io.fluxzero.sdk.web.WebRequest;
import io.fluxzero.sdk.web.WebRequestSettings;
import io.fluxzero.sdk.web.WebResponse;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.time.Duration;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.verify;

class FixtureWebRequestGatewayTest {

    private static final String ENDPOINT = "https://api.example.com/resource";

    @Test
    void synchronousFixtureRoutesNativeAsyncRequestToMockAndRetriesImmediately() {
        RetryingEndpoint endpoint = new RetryingEndpoint();

        TestFixture.create(endpoint)
                .whenApplying(fluxzero -> fluxzero.webRequestGateway().send(
                        WebRequest.get(ENDPOINT).build(), retrySettings()).join())
                .<WebResponse>expectResult(response -> response.getStatus() == 200)
                .expectOnlyWebRequests(WebRequest.get(ENDPOINT).build());

        assertEquals(2, endpoint.attempts.get());
    }

    @Test
    void asynchronousFixtureRoutesNativeBlockingRequestToMockAndRetriesImmediately() {
        RetryingEndpoint endpoint = new RetryingEndpoint();

        TestFixture.createAsync(endpoint)
                .whenApplying(fluxzero -> fluxzero.webRequestGateway().sendAndWait(
                        WebRequest.get(ENDPOINT).build(), retrySettings()))
                .<WebResponse>expectResult(response -> response.getStatus() == 200);

        assertEquals(2, endpoint.attempts.get());
    }

    @Test
    void asynchronousWorkflowUsesFixtureGatewayFromHandlerContext() {
        RetryingEndpoint endpoint = new RetryingEndpoint();

        TestFixture.createAsync(endpoint, new Workflow())
                .whenCommand(new CallEndpoint())
                .expectResult(200);

        assertEquals(2, endpoint.attempts.get());
    }

    @Test
    void asynchronousWorkflowPreservesSpiesAlongsideFixtureWebRequests() {
        RetryingEndpoint endpoint = new RetryingEndpoint();
        TestFixture fixture = TestFixture.createAsync(endpoint, new PublishingWorkflow()).spy();
        EventGateway eventGateway = fixture.getFluxzero().eventGateway();

        fixture.whenCommand(new CallEndpoint())
                .expectResult(200);

        assertEquals(2, endpoint.attempts.get());
        verify(eventGateway).publish(new EndpointCalled());
    }

    @Test
    void safePostRetriesMatchNativePolicyInSyncAndAsyncFixtures() {
        for (boolean async : new boolean[]{false, true}) {
            for (boolean withKey : new boolean[]{false, true}) {
                RetryingEndpoint endpoint = new RetryingEndpoint();
                TestFixture fixture = async ? TestFixture.createAsync(endpoint) : TestFixture.create(endpoint);
                var request = WebRequest.post(ENDPOINT);
                if (withKey) { request.header("Idempotency-Key", "stable-key"); }
                fixture.whenApplying(fc -> fc.webRequestGateway().send(request.build(),
                                retrySettings().toBuilder().retryPolicy(RetryPolicy.SAFE).retryJitter(true).build()).join())
                        .<WebResponse>expectResult(response -> response.getStatus() == (withKey ? 200 : 429));
                assertEquals(withKey ? 2 : 1, endpoint.attempts.get());
            }
        }
    }

    @ParameterizedTest
    @CsvSource({"false, false, " + ENDPOINT + ", 10, 1", "true, false, " + ENDPOINT + ", 10, 1",
                "false, false, " + ENDPOINT + ", invalid, 2", "true, true, " + ENDPOINT + ", 10, 2",
                "false, false, /local, 10, 2"})
    void onlyProxyRequestsStopRetryingOnValidRetryAfter(boolean async, boolean nativeClient, String url,
                                                       String header, int expectedAttempts) {
        var attempts = new AtomicInteger();
        var endpoint = new Object() {
            @HandleGet({ENDPOINT, "/local"})
            WebResponse handle() {
                attempts.incrementAndGet();
                return WebResponse.builder().status(429).header("Retry-After", header).build();
            }
        };
        var fixture = async ? TestFixture.createAsync(endpoint) : TestFixture.create(endpoint);
        var settings = retrySettings().toBuilder().useNativeHttpClient(nativeClient).build();
        var request = WebRequest.get(url).build();
        fixture.whenApplying(fc -> async ? fc.webRequestGateway().send(request, settings).join()
                                         : fc.webRequestGateway().sendAndWait(request, settings))
                .<WebResponse>expectResult(r -> r.getStatus() == 429 && header.equals(r.getHeader("Retry-After")));
        assertEquals(expectedAttempts, attempts.get());
    }

    private static WebRequestSettings retrySettings() {
        return WebRequestSettings.builder()
                .useNativeHttpClient(true)
                .redirectPolicy(RedirectPolicy.NEVER)
                .maxRetries(1)
                .retryableStatusCodes(Set.of(429))
                .retryDelay(Duration.ofDays(1))
                .build();
    }

    private static class RetryingEndpoint {
        private final AtomicInteger attempts = new AtomicInteger();

        @HandlePost(ENDPOINT)
        @HandleGet(ENDPOINT)
        WebResponse handle() {
            return attempts.getAndIncrement() == 0
                    ? WebResponse.builder().status(429).build()
                    : WebResponse.builder().status(200).build();
        }
    }

    private static class Workflow {
        @HandleCommand
        int handle(CallEndpoint ignored) {
            return Fluxzero.get().webRequestGateway().sendAndWait(
                    WebRequest.get(ENDPOINT).build(), retrySettings()).getStatus();
        }
    }

    private static class PublishingWorkflow {
        @HandleCommand
        int handle(CallEndpoint ignored) {
            Fluxzero.publishEvent(new EndpointCalled());
            return Fluxzero.get().webRequestGateway().sendAndWait(
                    WebRequest.get(ENDPOINT).build(), retrySettings()).getStatus();
        }
    }

    private record CallEndpoint() {
    }

    private record EndpointCalled() {
    }
}
