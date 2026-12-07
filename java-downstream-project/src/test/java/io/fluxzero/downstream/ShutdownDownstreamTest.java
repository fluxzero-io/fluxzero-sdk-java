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

package io.fluxzero.downstream;

import io.fluxzero.sdk.configuration.DefaultFluxzero;
import io.fluxzero.sdk.configuration.ShutdownOutcome;
import io.fluxzero.sdk.configuration.ShutdownStatus;
import io.fluxzero.sdk.test.TestFixture;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;

class ShutdownDownstreamTest {
    @Test
    void boundedShutdownWorksThroughTheFixtureAndTypedOutcome() throws Exception {
        var fixture = TestFixture.create(DefaultFluxzero.builder().shutdownTimeout(Duration.ofSeconds(10)));
        var app = fixture.getFluxzero();
        try {
            assertEquals(ShutdownStatus.Phase.ACTIVE, app.shutdownStatus().phase());
            ShutdownOutcome outcome = app.shutdown().toCompletableFuture().get(5, TimeUnit.SECONDS);
            assertEquals(ShutdownOutcome.Result.COMPLETED, outcome.result());
            assertEquals(ShutdownStatus.Phase.CLOSED, app.shutdownStatus().phase());
        } finally {
            app.close(true);
        }
    }
}
