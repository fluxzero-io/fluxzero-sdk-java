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

import io.fluxzero.common.Guarantee;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.publishing.WebRequestGateway;
import io.fluxzero.sdk.tracking.handling.HasLocalHandlers;
import io.fluxzero.sdk.web.WebRequest;
import io.fluxzero.sdk.web.WebRequestSettings;
import io.fluxzero.sdk.web.WebResponse;
import lombok.experimental.Delegate;

import java.time.Duration;
import java.time.Instant;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

final class FixtureWebRequestGateway implements WebRequestGateway {

    private final Fluxzero owner;
    @Delegate(types = HasLocalHandlers.class)
    private final WebRequestGateway delegate;
    private final Map<WebRequestGateway, FixtureWebRequestGateway> gateways;

    FixtureWebRequestGateway(Fluxzero owner, WebRequestGateway delegate) {
        this(owner, delegate, new IdentityHashMap<>());
        gateways.put(delegate, this);
    }

    private FixtureWebRequestGateway(Fluxzero owner, WebRequestGateway delegate,
                                     Map<WebRequestGateway, FixtureWebRequestGateway> gateways) {
        this.owner = owner;
        this.delegate = delegate;
        this.gateways = gateways;
    }

    @Override
    public void close() {
        delegate.close();
    }

    @Override
    public CompletableFuture<Void> sendAndForget(Guarantee guarantee, WebRequest... requests) {
        return Fluxzero.instance.get() == owner ? delegate.sendAndForget(guarantee, requests)
                : owner.apply(fc -> delegate.sendAndForget(guarantee, requests));
    }

    private CompletableFuture<WebResponse> attempt(WebRequest request, WebRequestSettings settings) {
        return Fluxzero.instance.get() == owner ? delegate.send(request, settings)
                : owner.apply(fc -> delegate.send(request, settings));
    }

    @Override
    public CompletableFuture<WebResponse> send(WebRequest request, WebRequestSettings settings) {
        if (!settings.isUseNativeHttpClient() && settings.getMaxRetries() == 0) {
            return attempt(request, settings);
        }
        int retries = settings.retriesFor(request.getMethod(), request.getHeaders());
        WebRequestSettings fixtureSettings = fixtureSettings(settings);
        CompletableFuture<WebResponse> result = attempt(request, fixtureSettings);
        for (int i = 0; i < retries; i++) {
            result = result.thenCompose(response -> shouldRetry(request, settings, response)
                    ? attempt(request, fixtureSettings)
                    : CompletableFuture.completedFuture(response));
        }
        return result;
    }

    @Override
    public WebResponse sendAndWait(WebRequest request, WebRequestSettings settings) {
        if (Fluxzero.instance.get() != owner) {
            return owner.apply(fc -> sendAndWait(request, settings));
        }
        if (!settings.isUseNativeHttpClient() && settings.getMaxRetries() == 0) {
            return delegate.sendAndWait(request, settings);
        }
        int retries = settings.retriesFor(request.getMethod(), request.getHeaders());
        WebRequestSettings fixtureSettings = fixtureSettings(settings);
        WebResponse result = delegate.sendAndWait(request, fixtureSettings);
        while (retries-- > 0 && shouldRetry(request, settings, result)) {
            result = delegate.sendAndWait(request, fixtureSettings);
        }
        return result;
    }

    private static boolean shouldRetry(WebRequest request, WebRequestSettings settings, WebResponse response) {
        return settings.getRetryableStatusCodes().contains(response.getStatus())
                && (!usesForwardProxy(request, settings) || response.retryAfter(Instant.now()).isEmpty());
    }

    private static boolean usesForwardProxy(WebRequest request, WebRequestSettings settings) {
        return !settings.isUseNativeHttpClient() && ExternalWebRequests.isHttpUrl(request.getPath());
    }

    @Override
    public WebRequestGateway forNamespace(String namespace) {
        WebRequestGateway namespaced = delegate.forNamespace(namespace);
        synchronized (gateways) {
            FixtureWebRequestGateway result = gateways.get(namespaced);
            if (result == null) {
                result = new FixtureWebRequestGateway(owner, namespaced, gateways);
                gateways.put(namespaced, result);
            }
            return result;
        }
    }

    private WebRequestSettings fixtureSettings(WebRequestSettings settings) {
        return settings.toBuilder()
                .useNativeHttpClient(false)
                .maxRetries(0)
                .retryDelay(Duration.ZERO)
                .build();
    }
}
