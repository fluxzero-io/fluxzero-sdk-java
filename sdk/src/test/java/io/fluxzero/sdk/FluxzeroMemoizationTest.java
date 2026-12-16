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

package io.fluxzero.sdk;

import io.fluxzero.sdk.test.TestFixture;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

class FluxzeroMemoizationTest {
    TestFixture fixture = TestFixture.create();

    @Test
    void memoizeScopesEntriesToCallingClassByDefault() {
        fixture.whenExecuting(fz -> FirstScope.memoize("key", "value"))
               .expectThat(fz -> {
                    assertEquals("value", FirstScope.get("key"));
                    assertNull(SecondScope.get("key"));
               });
    }

    @Test
    void memoizeGlobalSharesEntriesAcrossClasses() {
        fixture.whenExecuting(fz -> FirstScope.memoizeGlobally("key", "value"))
               .expectThat(fz -> {
                   assertEquals("value", FirstScope.getGlobal("key"));
                   assertEquals("value", SecondScope.getGlobal("key"));
               });
    }

    @Test
    void memoizeScopesEntriesToCurrentFluxzeroInstance() {
        TestFixture firstFixture = TestFixture.create();
        TestFixture secondFixture = TestFixture.create();

        firstFixture.whenExecuting(fz -> FirstScope.memoize("key", "first"))
                    .expectThat(fz -> assertEquals("first", FirstScope.get("key")));

        secondFixture.whenExecuting(fz -> {
                        assertNull(FirstScope.get("key"));
                        FirstScope.memoize("key", "second");
                    })
                    .expectThat(fz -> assertEquals("second", FirstScope.get("key")));

        firstFixture.whenNothingHappens()
                    .expectThat(fz -> assertEquals("first", FirstScope.get("key")));
    }

    @Test
    void memoizeIfAbsentRecomputesAfterExpiry() {
        AtomicInteger counter = new AtomicInteger();
        Supplier<Integer> lookup = () -> Fluxzero.memoizeIfAbsent(
                "key", k -> counter.incrementAndGet(), Duration.ofSeconds(10));

        assertEquals(1, lookup.get());
        fixture.givenElapsedTime(Duration.ofSeconds(11));
        assertEquals(2, lookup.get());
        assertEquals(2, lookup.get());
        fixture.givenElapsedTime(Duration.ofSeconds(9));
        assertEquals(2, lookup.get());
        fixture.givenElapsedTime(Duration.ofSeconds(1));
        assertEquals(3, lookup.get());
        assertEquals(3, lookup.get());
    }

    @Test
    void concurrentLookupsShareOneReplacementAfterExpiry() throws Exception {
        Fluxzero fluxzero = fixture.getFluxzero();
        Fluxzero.memoizeGlobally("key", 0, Duration.ZERO);
        AtomicInteger counter = new AtomicInteger();
        var start = new CyclicBarrier(2);
        Callable<Integer> lookup = () -> {
            start.await(5, TimeUnit.SECONDS);
            return fluxzero.apply(fz -> Fluxzero.memoizeGloballyIfAbsent("key", k -> {
                assertNull(Fluxzero.getGloballyMemoized(k));
                return counter.incrementAndGet();
            }, Duration.ofSeconds(10)));
        };

        try (var executor = Executors.newFixedThreadPool(2)) {
            var first = executor.submit(lookup);
            var second = executor.submit(lookup);
            assertEquals(1, first.get(5, TimeUnit.SECONDS));
            assertEquals(1, second.get(5, TimeUnit.SECONDS));
        }
        assertEquals(1, counter.get());
        assertEquals(1, Fluxzero.<String, Integer>getGloballyMemoized("key"));
    }

    @Test
    void memoizeReplacesExpiredValue() {
        Fluxzero.memoize("key", "expired", Duration.ZERO);
        String result = Fluxzero.memoize("key", (key, current) -> {
            assertNull(current);
            assertNull(Fluxzero.getMemoized(key));
            return "replacement";
        }, Duration.ofSeconds(10));

        assertEquals("replacement", result);
        assertEquals("replacement", Fluxzero.getMemoized("key"));
    }

    @Test
    void readingAnExpiredValueEvictsItEvenIfTheClockMovesBack() {
        Fluxzero.memoize("key", "expired", Duration.ZERO);
        assertNull(Fluxzero.getMemoized("key"));
        fixture.atFixedTime(Fluxzero.currentTime().minusSeconds(1));
        assertNull(Fluxzero.getMemoized("key"));
    }

    @Test
    void failedRefreshEvictsExpiredValueAndAllowsCachingNull() {
        Fluxzero.memoize("key", "expired", Duration.ZERO);
        assertThrows(IllegalStateException.class, () -> Fluxzero.memoizeIfAbsent("key", k -> {
            throw new IllegalStateException();
        }));
        fixture.atFixedTime(Fluxzero.currentTime().minusSeconds(1));
        assertNull(Fluxzero.getMemoized("key"));
        assertNull(Fluxzero.memoizeIfAbsent("key", k -> null));
        assertNull(Fluxzero.memoizeIfAbsent("key", k -> "unexpected"));
    }

    @Test
    void memoizeSuppliesCurrentValue() {
        assertEquals(1,
                     Fluxzero.<String, Integer>memoize("key",
                                                       (key, current) -> current == null ? 1 : current + 1));
        assertEquals(2,
                     Fluxzero.<String, Integer>memoize("key",
                                                       (key, current) -> current == null ? 1 : current + 1));
    }

    @Test
    void removeMemoizedRemovesScopedEntry() {
        fixture.whenExecuting(fz -> FirstScope.memoize("key", "value"))
               .expectThat(fz -> {
                   assertEquals("value", fz.memoization().remove(new Fluxzero.MemoizationKey(FirstScope.class, "key")));
                   assertNull(FirstScope.get("key"));
               });
    }

    private static class FirstScope {
        static void memoize(String key, String value) {
            Fluxzero.memoize(key, value);
        }

        static void memoizeGlobally(String key, String value) {
            Fluxzero.memoizeGlobally(key, value);
        }

        static String get(String key) {
            return Fluxzero.getMemoized(key);
        }

        static String getGlobal(String key) {
            return Fluxzero.getGloballyMemoized(key);
        }
    }

    private static class SecondScope {
        static String get(String key) {
            return Fluxzero.getMemoized(key);
        }

        static String getGlobal(String key) {
            return Fluxzero.getGloballyMemoized(key);
        }
    }
}
