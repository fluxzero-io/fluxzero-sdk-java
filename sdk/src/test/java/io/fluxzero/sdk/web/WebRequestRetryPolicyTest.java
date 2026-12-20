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

package io.fluxzero.sdk.web;

import io.fluxzero.common.api.Metadata;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

class WebRequestRetryPolicyTest {
    private final WebRequestSettings safe = WebRequestSettings.builder()
            .maxRetries(2).retryPolicy(RetryPolicy.SAFE).build();

    @Test
    void safeRetriesRequireIdempotentMethodOrOneStableKey() {
        for (String method : List.of("GET", "HEAD", "PUT", "DELETE", "OPTIONS", "TRACE")) {
            assertEquals(2, safe.retriesFor(method, Map.of()));
        }
        for (String method : List.of("POST", "PATCH", "get", "CUSTOM")) {
            assertEquals(0, safe.retriesFor(method, Map.of()));
            assertEquals(2, safe.retriesFor(method, Map.of("idempotency-key", List.of("stable-key"))));
        }
        assertEquals(0, safe.retriesFor("POST", Map.of("Idempotency-Key", List.of(" "))));
        assertEquals(0, safe.retriesFor("POST", Map.of("Idempotency-Key", List.of("a", "b"))));
        assertEquals(0, safe.retriesFor("POST", Map.of("Idempotency-Key", List.of("a"),
                                                     "idempotency-key", List.of("a"))));
    }

    @Test
    void compatibilityAndExplicitApplicationGuaranteePreserveConfiguredRetries() {
        for (RetryPolicy policy : List.of(RetryPolicy.LEGACY, RetryPolicy.IDEMPOTENT)) {
            assertEquals(2, safe.toBuilder().retryPolicy(policy).build().retriesFor("POST", Map.of()));
        }
        assertEquals(0, safe.toBuilder().maxRetries(-1).build().retriesFor("GET", Map.of()));
    }

    @Test
    void oldSettingsUseLegacyPolicyAndFixedDelayWhileNewSettingsRoundTrip() {
        var old = Metadata.of("settings", "{\"maxRetries\":2}").get("settings", WebRequestSettings.class);
        assertEquals(RetryPolicy.LEGACY, old.getRetryPolicy());
        assertFalse(old.isRetryJitter());
        assertEquals(2, old.retriesFor("POST", Map.of()));
        var configured = safe.toBuilder().retryJitter(true).build();
        assertEquals(configured, Metadata.of("settings", configured).get("settings", WebRequestSettings.class));
    }

    @Test
    void retryAfterAcceptsHttpDatesWithSecondPrecision() {
        var now = Instant.parse("1994-11-06T08:49:27.250Z");
        for (String date : List.of("Sun, 06 Nov 1994 08:49:37 GMT", "Sunday, 06-Nov-94 08:49:37 GMT",
                                   "Sun Nov  6 08:49:37 1994", "Sun Nov 06 08:49:37 1994")) {
            assertEquals(Duration.ofMillis(9750), response(date).retryAfter(now).orElseThrow(), date);
            assertEquals(Duration.ZERO, response(date).retryAfter(now.plusSeconds(10)).orElseThrow(), date);
        }
        // Beyond the 50-year cutoff, the date resolves to Monday in 1944.
        assertEquals(Duration.ZERO, response("Monday, 06-Nov-44 08:49:37 GMT").retryAfter(now).orElseThrow());
        var boundary = response("Sunday, 06-Nov-44 08:49:37 GMT");
        assertTrue(boundary.retryAfter(now).isEmpty());
        var cutoff = Instant.parse("1994-11-06T08:49:37Z");
        assertEquals(Duration.between(cutoff, Instant.parse("2044-11-06T08:49:37Z")),
                     boundary.retryAfter(cutoff).orElseThrow());
    }

    @Test
    void retryAfterAcceptsAnEndOfDayLeapSecondOnly() {
        var now = Instant.parse("2016-12-31T23:59:50Z");
        var cutoff = Instant.parse("1966-12-31T23:59:59Z");
        assertTrue(response("Saturday, 31-Dec-16 23:59:60 GMT").retryAfter(cutoff).isEmpty());
        for (String date : List.of("Sat, 31 Dec 2016 23:59:60 GMT", "Saturday, 31-Dec-16 23:59:60 GMT",
                                   "Sat Dec 31 23:59:60 2016")) {
            assertEquals(Duration.ofSeconds(10), response(date).retryAfter(now).orElseThrow(), date);
            assertTrue(response(date.replace("23:59", "22:59")).retryAfter(now.minusSeconds(7200)).isEmpty());
        }
    }

    @Test
    void retryAfterRejectsInvalidHttpDateFieldWidths() {
        var now = Instant.parse("1994-11-06T08:49:27Z");
        for (String date : List.of("Sun, 006 Nov 1994 08:49:37 GMT", "Sun, 6 Nov 1994 08:49:37 GMT",
                                   "Sun, 06 Nov +01994 08:49:37 GMT", "Sun Nov  6 08:49:37 +01994",
                                   "Sunday, 6-Nov-94 08:49:37 GMT")) {
            assertTrue(response(date).retryAfter(now).isEmpty(), date);
        }
    }

    private static WebResponse response(String value) {
        return WebResponse.builder().header("Retry-After", value).build();
    }

    @Test
    void retryAfterDistinguishesZeroFromAnUnusableHeader() {
        var now = Instant.EPOCH;
        assertEquals(Optional.of(Duration.ZERO), response("0").retryAfter(now));
        assertEquals(Optional.of(Duration.ofSeconds(Long.MAX_VALUE)), response("9223372036854775808").retryAfter(now));
        assertTrue(WebResponse.builder().build().retryAfter(now).isEmpty());
        assertEquals(Optional.of(Duration.ofSeconds(2)), response(" \t02\t ").retryAfter(now));
        assertTrue(response("3, 5").retryAfter(Instant.MAX).isEmpty());
        for (String value : List.of("", "-10", "+5", "1.5", "3, 5", "0\r\n", "9223372036854775808x", "tomorrow")) {
            assertTrue(response(value).retryAfter(now).isEmpty(), value);
        }
    }

    @Test
    void retryAfterNeverShortensTheLocalDelay() {
        var settings = safe.toBuilder().retryDelay(Duration.ofMillis(1500)).build();
        for (String value : List.of("", "0", "1", "-1", "+5", "1.5", "3, 5", "tomorrow",
                                    "Sun, 06 Nov 1994 08:49:37 GMT", "Mon, 31 Feb 2099 10:00:00 GMT")) {
            assertEquals(settings.getRetryDelay(), settings.nextHttpRetryDelay(response(value)), value);
        }
        var missing = WebResponse.builder().header("Retry-After", Collections.singletonList(null)).build();
        assertEquals(settings.getRetryDelay(), settings.nextHttpRetryDelay(missing));
        assertTrue(missing.retryAfter(Instant.EPOCH).isEmpty());
        var repeated = WebResponse.builder().header("Retry-After", List.of("2", "3")).build();
        assertEquals(settings.getRetryDelay(), settings.nextHttpRetryDelay(repeated));
        assertTrue(repeated.retryAfter(Instant.EPOCH).isEmpty());
        var duplicate = WebResponse.builder().header("retry-after", "2").header("Retry-After", "2").build();
        assertEquals(settings.getRetryDelay(), settings.nextHttpRetryDelay(duplicate));
        assertTrue(duplicate.retryAfter(Instant.EPOCH).isEmpty());
        var padded = WebResponse.builder().header("ReTrY-AfTeR", "  002 ").build();
        assertEquals(Duration.ofSeconds(2), settings.nextHttpRetryDelay(padded));
        var huge = WebResponse.builder().header("Retry-After", "9223372036854775808").build();
        assertEquals(Duration.ofSeconds(Long.MAX_VALUE), settings.nextHttpRetryDelay(huge));
    }

    @Test
    void jitterVariesEvenForSubMillisecondDelays() {
        for (Duration delay : List.of(Duration.ofNanos(1), Duration.ofNanos(100), Duration.ofMillis(1))) {
            var random = new java.util.Random(123);
            var settings = safe.toBuilder().retryDelay(delay).retryJitter(true).build();
            var values = new java.util.HashSet<Duration>();
            for (int i = 0; i < 30; i++) {
                values.add(settings.nextRetryDelay(random));
            }
            assertTrue(values.size() > 1);
        }
    }

    @Test
    void jitterRemainsNonnegativeAndWithinConfiguredDelayWithoutOverflow() {
        for (Duration delay : List.of(Duration.ZERO, Duration.ofNanos(1), Duration.ofMillis(200),
                                      Duration.ofSeconds(Long.MAX_VALUE))) {
            var settings = safe.toBuilder().retryDelay(delay).retryJitter(true).build();
            for (int i = 0; i < 100; i++) {
                Duration actual = settings.nextRetryDelay();
                assertTrue(actual.compareTo(delay.dividedBy(2)) >= 0);
                assertTrue(actual.compareTo(delay) <= 0);
            }
            assertEquals(delay, settings.toBuilder().retryJitter(false).build().nextRetryDelay());
        }
        assertEquals(Duration.ZERO, safe.toBuilder().retryDelay(Duration.ofSeconds(-1))
                .retryJitter(true).build().nextRetryDelay());
    }
}
