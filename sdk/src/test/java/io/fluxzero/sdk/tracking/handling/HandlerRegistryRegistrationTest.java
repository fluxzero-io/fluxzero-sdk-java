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

package io.fluxzero.sdk.tracking.handling;

import io.fluxzero.common.Registration;
import io.fluxzero.common.handling.HandlerFilter;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class HandlerRegistryRegistrationTest {
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void failingSecondRegistryRollsBackTheFirstAndPreservesBothFailures(boolean filtered) {
        var first = mock(HandlerRegistry.class);
        var second = mock(HandlerRegistry.class);
        var target = new Object();
        var filter = mock(HandlerFilter.class);
        var failure = new IllegalStateException("registration");
        var cleanup = new IllegalArgumentException("rollback");
        Registration acquired = mock(Registration.class);
        doThrow(cleanup).when(acquired).cancel();
        if (filtered) {
            when(first.registerHandler(target, filter)).thenReturn(acquired);
            when(second.registerHandler(target, filter)).thenThrow(failure);
        } else {
            when(first.registerHandler(target)).thenReturn(acquired);
            when(second.registerHandler(target)).thenThrow(failure);
        }
        HandlerRegistry registry = new HandlerRegistry.MergedHandlerRegistry(first, second);
        assertSame(failure, assertThrows(IllegalStateException.class, () -> {
            if (filtered) { registry.registerHandler(target, filter); }
            else { registry.registerHandler(target); }
        }));
        verify(acquired).cancel();
        assertArrayEquals(new Throwable[]{cleanup}, failure.getSuppressed());
    }
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void rollbackThrowingTheOriginalFailureDoesNotReplaceIt(boolean filtered) {
        var first = mock(HandlerRegistry.class);
        var second = mock(HandlerRegistry.class);
        var target = new Object();
        var filter = mock(HandlerFilter.class);
        var failure = new IllegalStateException("shared failure");
        Registration acquired = () -> { throw failure; };
        if (filtered) {
            when(first.registerHandler(target, filter)).thenReturn(acquired);
            when(second.registerHandler(target, filter)).thenThrow(failure);
        } else {
            when(first.registerHandler(target)).thenReturn(acquired);
            when(second.registerHandler(target)).thenThrow(failure);
        }
        HandlerRegistry registry = new HandlerRegistry.MergedHandlerRegistry(first, second);
        assertSame(failure, assertThrows(IllegalStateException.class, () -> {
            if (filtered) { registry.registerHandler(target, filter); }
            else { registry.registerHandler(target); }
        }));
        assertEquals(0, failure.getSuppressed().length);
    }

}
