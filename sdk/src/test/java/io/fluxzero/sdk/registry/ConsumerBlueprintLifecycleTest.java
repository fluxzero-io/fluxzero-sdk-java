/*
 * Copyright (c) Fluxzero IP B.V. or its affiliates. All Rights Reserved.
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
package io.fluxzero.sdk.registry;

import io.fluxzero.common.api.tracking.ConsumerFilter;
import io.fluxzero.sdk.common.serialization.Serializer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ConsumerBlueprintLifecycleTest {

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void failingInitialProjectionCancelsTheSerializerListenerAndPreservesTheOriginalFailure(boolean cleanupFails) {
        Serializer serializer = mock(Serializer.class);
        var activationFailure = new IllegalStateException("initial projection failed");
        var cleanupFailure = new IllegalStateException("listener cancellation failed");
        var cancellations = new AtomicInteger();
        when(serializer.observeConsumerFilters(any())).thenReturn(() -> {
            cancellations.incrementAndGet();
            if (cleanupFails) { throw cleanupFailure; }
        });
        when(serializer.describeConsumerFilter(any())).thenThrow(activationFailure);

        assertSame(activationFailure, assertThrows(IllegalStateException.class, () ->
                new ConsumerBlueprint(serializer, ConsumerFilter::unrestricted, () -> 1L)));
        assertEquals(1, cancellations.get());
        assertEquals(cleanupFails ? List.of(cleanupFailure) : List.of(), List.of(activationFailure.getSuppressed()));
    }

    @Test
    void aFailedSerializerCancellationStillRemovesProjectionListeners() {
        Serializer serializer = mock(Serializer.class);
        var refresh = new AtomicReference<Runnable>();
        var cancellationFailure = new IllegalStateException("listener cancellation failed");
        when(serializer.observeConsumerFilters(any())).thenAnswer(invocation -> {
            refresh.set(invocation.getArgument(0));
            return (io.fluxzero.common.Registration) () -> { throw cancellationFailure; };
        });
        when(serializer.describeConsumerFilter(any())).thenAnswer(invocation -> invocation.getArgument(0));
        ConsumerBlueprint blueprint = new ConsumerBlueprint(serializer, ConsumerFilter::unrestricted, () -> 1L);
        var notifications = new AtomicInteger();
        blueprint.observe(filter -> notifications.incrementAndGet());

        assertSame(cancellationFailure, assertThrows(IllegalStateException.class, blueprint::close));
        refresh.get().run();
        assertEquals(0, notifications.get(), "A remaining serializer callback must not notify closed registrations");
    }
}
