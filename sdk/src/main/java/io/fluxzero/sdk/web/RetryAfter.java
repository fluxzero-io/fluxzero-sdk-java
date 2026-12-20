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

import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.time.format.TextStyle;
import java.util.Locale;
import java.util.Optional;
import java.util.function.Supplier;

import static java.time.ZoneOffset.UTC;
import static java.time.format.ResolverStyle.STRICT;
import static java.time.temporal.ChronoField.YEAR;

/** Retry-After and the three HTTP-date formats from RFC 9110, sections 10.2.3 and 5.6.7. */
final class RetryAfter {
    private static final DateTimeFormatter imfFixdate = new DateTimeFormatterBuilder()
            .appendPattern("EEE, dd MMM ").appendValue(YEAR, 4).appendPattern(" HH:mm:ss 'GMT'")
            .toFormatter(Locale.US).withResolverStyle(STRICT);
    private static final DateTimeFormatter asctime = new DateTimeFormatterBuilder()
            .appendPattern("EEE MMM ppd HH:mm:ss ").appendValue(YEAR, 4)
            .toFormatter(Locale.US).withResolverStyle(STRICT);
    private static final DateTimeFormatter rfc850 = DateTimeFormatter.ofPattern("', 'dd-MMM-uu HH:mm:ss 'GMT'", Locale.US)
            .withResolverStyle(STRICT);

    static Optional<Duration> delay(WebResponse response, Supplier<Instant> clock) {
        var values = response.getHeaders("Retry-After");
        if (values == null || values.size() != 1 || values.getFirst() == null) {
            return Optional.empty();
        }
        String value = values.getFirst();
        int start = 0, end = value.length();
        while (start < end && isWhitespace(value.charAt(start))) {
            start++;
        }
        while (start < end && isWhitespace(value.charAt(end - 1))) {
            end--;
        }
        if (start == end) {
            return Optional.empty();
        }
        long seconds = 0;
        for (int i = start; i < end; i++) {
            int digit = value.charAt(i) - '0';
            if (digit < 0 || digit > 9) {
                // All HTTP dates start with a weekday and are at most 33 characters long.
                return i == start && end - start <= 33
                        ? parseDate(value.substring(start, end), clock.get()) : Optional.empty();
            }
            // Saturate on overflow, but still validate every digit.
            seconds = seconds > (Long.MAX_VALUE - digit) / 10 ? Long.MAX_VALUE : seconds * 10 + digit;
        }
        return Optional.of(Duration.ofSeconds(seconds));
    }

    private static boolean isWhitespace(char c) {
        return c == ' ' || c == '\t';
    }

    private static Optional<Duration> parseDate(String value, Instant now) {
        try {
            // java.time rejects 23:59:60. Map the HTTP leap second to the following midnight.
            boolean leapSecond = value.contains("23:59:60");
            if (leapSecond) {
                value = value.replace("23:59:60", "23:59:59");
            }
            int comma = value.indexOf(',');
            Instant target = switch (comma) {
                case -1 -> LocalDateTime.parse(value, asctime).toInstant(UTC);
                case 3 -> LocalDateTime.parse(value, imfFixdate).toInstant(UTC);
                default -> parseRfc850(value, comma, now, leapSecond);
            };
            if (target == null) {
                return Optional.empty();
            }
            if (leapSecond) {
                target = target.plusSeconds(1);
            }
            return Optional.of(target.isAfter(now) ? Duration.between(now, target) : Duration.ZERO);
        } catch (DateTimeException invalid) {
            return Optional.empty();
        }
    }

    private static Instant parseRfc850(String value, int comma, Instant now, boolean leapSecond) {
        // Resolve the two-digit year before checking the weekday, which differs between centuries.
        var date = LocalDateTime.parse(value.substring(comma), rfc850);
        var latest = now.atOffset(UTC).plusYears(50).minusSeconds(leapSecond ? 1 : 0).toLocalDateTime();
        int year = latest.getYear() - Math.floorMod(latest.getYear() - date.getYear(), 100);
        if (year == latest.getYear() && date.isAfter(latest.withYear(date.getYear()))) {
            year -= 100;
        }
        var target = date.withYear(year);
        String weekday = target.getDayOfWeek().getDisplayName(TextStyle.FULL, Locale.US);
        return target.getDayOfMonth() == date.getDayOfMonth() && value.substring(0, comma).equals(weekday)
                ? target.toInstant(UTC) : null;
    }
}
