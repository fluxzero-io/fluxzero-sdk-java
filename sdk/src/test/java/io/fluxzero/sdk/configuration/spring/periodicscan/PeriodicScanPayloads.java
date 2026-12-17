/*
 * Copyright (c) Fluxzero IP B.V. or its affiliates. All Rights Reserved.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package io.fluxzero.sdk.configuration.spring.periodicscan;

import io.fluxzero.sdk.configuration.spring.ConditionalOnProperty;
import io.fluxzero.sdk.scheduling.Periodic;
import io.fluxzero.sdk.tracking.TrackSelf;
import io.fluxzero.sdk.tracking.handling.HandleSchedule;
import org.springframework.stereotype.Component;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Payload classes discovered by the {@code @Periodic} component scan test. Each is guarded by a property so that
 * other Spring tests that scan the parent package do not discover them.
 */
public final class PeriodicScanPayloads {
    private PeriodicScanPayloads() {
    }

    /**
     * Counts the runs of {@link CountingPayload}, the one payload that the scan test lets run.
     */
    public static final AtomicInteger countedRuns = new AtomicInteger();

    @Periodic(delay = 1, timeUnit = TimeUnit.MINUTES)
    @ConditionalOnProperty("periodicScanTest")
    public static class CountingPayload {
        @HandleSchedule
        void handle() {
            countedRuns.incrementAndGet();
        }
    }

    @Periodic(delay = 1, timeUnit = TimeUnit.MINUTES)
    @ConditionalOnProperty("periodicScanTest")
    public static class NoArgPayload {
        @HandleSchedule
        void handle() {
        }
    }

    @Periodic(delay = 1, timeUnit = TimeUnit.MINUTES)
    @ConditionalOnProperty("periodicScanTest")
    public static class ParamPayload {
        @HandleSchedule
        void handle(ParamPayload self) {
        }
    }

    @Periodic(delay = 1, timeUnit = TimeUnit.MINUTES)
    @ConditionalOnProperty("periodicScanTest")
    @Component
    public static class BeanPayload {
        @HandleSchedule
        void handle() {
        }
    }

    @Periodic(delay = 1, timeUnit = TimeUnit.MINUTES)
    @ConditionalOnProperty("periodicScanTest")
    @TrackSelf
    public static class SelfTrackedPayload {
        @HandleSchedule
        void handle() {
        }
    }

    @Periodic(delay = 1, timeUnit = TimeUnit.MINUTES)
    @ConditionalOnProperty("periodicScanTest")
    public static class HandledElsewhere {
    }
}
