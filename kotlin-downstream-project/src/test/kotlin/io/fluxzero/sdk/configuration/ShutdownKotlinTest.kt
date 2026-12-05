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

package io.fluxzero.sdk.configuration

import io.fluxzero.common.Guarantee
import io.fluxzero.common.MessageType
import io.fluxzero.sdk.Fluxzero
import io.fluxzero.sdk.common.Message
import io.fluxzero.sdk.configuration.client.LocalClient
import io.fluxzero.sdk.tracking.ConsumerConfiguration
import io.fluxzero.sdk.tracking.client.DefaultTracker
import io.fluxzero.sdk.test.TestFixture
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.Duration
import java.util.concurrent.TimeUnit
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch

class ShutdownKotlinTest {
    @Test
    fun customTrackingClientCanReturnItsBatchCompletionWithAnExplicitOwner() {
        val client = LocalClient.newInstance(null)
        val app = DefaultFluxzero.builder().shutdownTimeout(Duration.ofSeconds(10))
            .disableShutdownHook().makeApplicationInstance(false).disableKeepalive()
            .disableScheduledCommandHandler().disableApplicationLifecycleMetrics()
            .disableCacheEvictionMetrics().disableTrackingMetrics().build(client)
        val transport = client.forNamespace("kotlin-owned").getTrackingClient(MessageType.CUSTOM, "work")
        val configuration = ConsumerConfiguration.builder().name("kotlin-owned").namespace("kotlin-owned")
            .minIndex(0L).awaitAsyncResults(false).build()
        val entered = CountDownLatch(1)
        val completion = CompletableFuture<Void>()
        val registration = DefaultTracker.startAsync({ messages ->
            assertSame(app, Fluxzero.get())
            assertEquals(1, messages.size)
            entered.countDown()
            completion
        }, configuration, transport, app)
        try {
            client.forNamespace("kotlin-owned").getGatewayClient(MessageType.CUSTOM, "work")
                .append(Guarantee.STORED, Message("accepted").serialize(app.serializer())).join()
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            val stopping = app.shutdown().toCompletableFuture()
            assertFalse(stopping.isDone)
            completion.complete(null)
            assertEquals(ShutdownOutcome.Result.COMPLETED, stopping.get(5, TimeUnit.SECONDS).result())
        } finally {
            completion.complete(null)
            registration.cancel()
            app.close(true)
        }
    }

    @Test
    fun boundedShutdownWorksThroughTheFixtureAndTypedOutcome() {
        val fixture = TestFixture.create(DefaultFluxzero.builder().shutdownTimeout(Duration.ofSeconds(10)))
        val app = fixture.fluxzero
        try {
            assertEquals(ShutdownStatus.Phase.ACTIVE, app.shutdownStatus().phase())
            val outcome: ShutdownOutcome = app.shutdown().toCompletableFuture().get(5, TimeUnit.SECONDS)
            assertEquals(ShutdownOutcome.Result.COMPLETED, outcome.result())
            assertEquals(ShutdownStatus.Phase.CLOSED, app.shutdownStatus().phase())
        } finally {
            app.close(true)
        }
    }
}
