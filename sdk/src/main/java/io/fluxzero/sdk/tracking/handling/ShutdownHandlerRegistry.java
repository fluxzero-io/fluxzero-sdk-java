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

package io.fluxzero.sdk.tracking.handling;

import io.fluxzero.common.MessageType;
import io.fluxzero.common.Registration;
import io.fluxzero.common.handling.HandlerFilter;
import io.fluxzero.sdk.common.serialization.DeserializingMessage;
import io.fluxzero.sdk.configuration.ShutdownCoordinator;

import java.util.Optional;
import java.util.concurrent.CompletableFuture;

/**
 * SDK-owned local registry decorator installed only for explicitly bounded application shutdown.
 * Internal SDK infrastructure, not an application extension point.
 */
public final class ShutdownHandlerRegistry implements HandlerRegistry {
    private final HandlerRegistry delegate;
    private final ShutdownCoordinator shutdown;

    public ShutdownHandlerRegistry(HandlerRegistry delegate, ShutdownCoordinator shutdown) {
        this.delegate = delegate;
        this.shutdown = shutdown;
    }

    @Override
    public Optional<CompletableFuture<Object>> handle(DeserializingMessage message) {
        return shutdown.handleLocal(() -> delegate.handle(message), result -> result.orElse(null));
    }

    @Override
    public Optional<CompletableFuture<Object>> handle(DeserializingMessage message, boolean allowExternalPublication) {
        return shutdown.handleLocal(() -> delegate.handle(message, allowExternalPublication), r -> r.orElse(null));
    }

    @Override
    public LocalHandlerResult handleResult(DeserializingMessage message) {
        return shutdown.handleLocal(() -> delegate.handleResult(message),
                                    r -> r.isHandled() && !r.isCompletedSuccessfully() ? r.asFuture() : null);
    }

    @Override
    public LocalHandlerResult handleResult(DeserializingMessage message, boolean allowExternalPublication) {
        return shutdown.handleLocal(() -> delegate.handleResult(message, allowExternalPublication),
                                    r -> r.isHandled() && !r.isCompletedSuccessfully() ? r.asFuture() : null);
    }

    @Override
    public LocalHandlerResult handleResult(LocalHandlerInput input) {
        return shutdown.handleLocal(() -> delegate.handleResult(input),
                                    r -> r.isHandled() && !r.isCompletedSuccessfully() ? r.asFuture() : null);
    }

    @Override
    public boolean handleLocal(LocalExecution execution) {
        return shutdown.handleLocal(() -> delegate.handleLocal(execution),
                                    handled -> handled && !execution.isCompletedSuccessfully()
                                            ? execution.getResultFuture() : null);
    }

    @Override
    public boolean canSkipLocalHandling(MessageType messageType, Class<?> payloadType) {
        return delegate.canSkipLocalHandling(messageType, payloadType);
    }

    @Override
    public boolean canHandle(DeserializingMessage message) { return delegate.canHandle(message); }

    @Override
    public boolean supportsDeferredExternalization() { return delegate.supportsDeferredExternalization(); }

    @Override
    public boolean hasLocalHandlers() { return delegate.hasLocalHandlers(); }

    @Override
    public void retireLocalHandlers() { delegate.retireLocalHandlers(); }

    @Override
    public void prepareLocalHandlerTeardown() { delegate.prepareLocalHandlerTeardown(); }

    @Override
    public void setSelfHandlerFilter(HandlerFilter filter) { delegate.setSelfHandlerFilter(filter); }

    @Override
    public Registration registerHandler(Object target, HandlerFilter filter) {
        return shutdown.register(() -> delegate.registerHandler(target, filter));
    }
}
