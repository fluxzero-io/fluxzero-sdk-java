/*
 * Copyright (c) Fluxzero IP or its affiliates. All Rights Reserved.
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

package io.fluxzero.sdk.test;

import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.configuration.DefaultFluxzero;
import io.fluxzero.sdk.configuration.FluxzeroBuilder;
import io.fluxzero.sdk.configuration.client.LocalClient;
import io.fluxzero.sdk.persisting.caching.DefaultCache;
import io.fluxzero.sdk.scheduling.Schedule;
import io.fluxzero.sdk.tracking.handling.HandleCommand;
import io.fluxzero.sdk.tracking.handling.authentication.UserProvider;
import io.fluxzero.sdk.web.HandlePost;
import io.fluxzero.sdk.web.WebRequest;
import lombok.experimental.Delegate;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TestFixtureIsolationTest {
    private static final Instant NOW = Instant.parse("2026-01-01T00:00:00Z");

    @Test
    void customBuilderRemainsSingleUseEvenAfterReplacingItsPropertySource() {
        var builder = new CustomBuilder();
        var original = builder.propertySource();
        var first = TestFixture.create(builder);
        builder.replacePropertySource(ignored -> original);
        assertThrows(IllegalStateException.class, () -> TestFixture.create(builder));
        assertThrows(IllegalStateException.class, first::async);
        first.whenExecuting(fc -> fc.eventGateway().publish("first")).expectOnlyEvents("first");
    }

    private static class CustomBuilder implements FluxzeroBuilder {
        @Delegate
        private final FluxzeroBuilder delegate = DefaultFluxzero.builder();
    }

    @Test
    void fixtureNeverReplacesTheGlobalApplication() {
        var builder = DefaultFluxzero.builder().makeApplicationInstance(true);
        var fixture = TestFixture.create(builder);
        assertFalse(fixture.getFluxzero().configuration().makeApplicationInstance());
        assertFalse(fixture.async().getFluxzero().configuration().makeApplicationInstance());
        assertTrue(builder.makeApplicationInstance());
    }

    @Test
    void aliasesAreCopiedAtCreationAndFixtureChangesStayLocal() {
        var builder = DefaultFluxzero.builder();
        builder.serializer().registerTypeAlias("old.Name", Name.class.getName());
        var first = TestFixture.create(builder);
        builder.serializer().registerTypeAlias("later.Name", Name.class.getName());
        var copy = first.async().registerTypeAlias("copy.Name", Name.class.getName());
        assertEquals(Name.class.getName(), copy.getFluxzero().serializer().upcastType("old.Name"));
        assertEquals(Name.class.getName(), copy.getFluxzero().serializer().upcastType("copy.Name"));
        assertEquals("later.Name", copy.getFluxzero().serializer().upcastType("later.Name"));
        assertEquals("copy.Name", first.getFluxzero().serializer().upcastType("copy.Name"));
    }

    @Test
    void closingACopyLeavesTheOriginalCacheAndClientUsable() {
        var cache = new DefaultCache();
        var builder = DefaultFluxzero.builder().replaceCache(cache);
        var client = LocalClient.newInstance(Duration.ofMinutes(5), Duration.ofSeconds(2));
        var first = TestFixture.createAsync(builder, client);
        assertThrows(IllegalStateException.class, () -> TestFixture.createAsync(builder, client));
        var copy = first.sync();
        var other = TestFixture.create(builder);
        var copiedClient = (LocalClient) copy.getFluxzero().client().unwrap();
        assertNotSame(client, copiedClient);
        assertEquals(client.getMessageExpiration(), copiedClient.getMessageExpiration());
        assertEquals(client.getInitialPositionLag(), copiedClient.getInitialPositionLag());
        cache.put("entry", "parent");
        assertNull(copy.getFluxzero().cache().get("entry"));
        assertNull(other.getFluxzero().cache().get("entry"));
        copy.closeAfterTest();
        assertEquals("parent", first.getFluxzero().cache().get("entry"));
        first.whenExecuting(fc -> fc.eventGateway().publish("still here")).expectOnlyEvents("still here");
    }

    @Test
    void requestCreationAndDirectGatewayDispatchUseTheOwnersClockAndProperties() {
        var first = TestFixture.create(new Object() {
            @HandlePost("/time")
            String time(WebRequest request) {
                return request.getTimestamp() + "/" + Fluxzero.get().propertySource().get("fixture.name");
            }
        }).atFixedTime(NOW).withProperty("fixture.name", "first");
        var gateway = first.getFluxzero().webRequestGateway();
        var request = WebRequest.post("/time").payload("body").build();
        var other = TestFixture.create().atFixedTime(NOW.plusSeconds(5)).withProperty("fixture.name", "other");
        first.whenPost("/time", "body").expectResult(NOW + "/first");
        assertEquals(NOW + "/first", gateway.sendAndWait(request).getPayloadAs(String.class));
        assertEquals(NOW + "/first", gateway.forNamespace(null).send(request).join().getPayloadAs(String.class));
        assertSame(other.getFluxzero(), Fluxzero.get());
    }

    @Test
    void reusingABuilderDoesNotInstallAnotherFixturesProviderClockOrObservers() {
        var builder = DefaultFluxzero.builder();
        builder.cache();
        var first = TestFixture.create(builder).atFixedTime(NOW);
        try (var application = builder.disableShutdownHook().build(LocalClient.newInstance(null))) {
            assertNotSame(first.getFluxzero().cache(), application.cache());
        }
        var second = TestFixture.create(builder).atFixedTime(NOW.plusSeconds(5));
        assertSame(UserProvider.defaultUserProvider, builder.userProvider());
        assertEquals(NOW, first.getCurrentTime());
        second.whenExecuting(fc -> fc.eventGateway().publish("second")).expectOnlyEvents("second");
        first.whenExecuting(fc -> fc.eventGateway().publish("first")).expectOnlyEvents("first");
    }

    @Test
    void siblingsKeepTheirProviderAndClockAndRecordTheirOwnMessages() {
        var first = TestFixture.create().atFixedTime(NOW);
        var production = first.withProductionUserProvider();
        var other = first.async().atFixedTime(NOW.plusSeconds(5));
        assertInstanceOf(TestUserProvider.class, other.getFluxzero().userProvider());
        assertSame(UserProvider.defaultUserProvider, production.async().sync().getFluxzero().userProvider());
        assertEquals(NOW, first.getCurrentTime());
        assertEquals(NOW, production.getCurrentTime());
        first.whenExecuting(fc -> fc.eventGateway().publish("first")).expectOnlyEvents("first");
        production.whenExecuting(fc -> fc.eventGateway().publish("production")).expectOnlyEvents("production");
    }

    @Test
    void copiesReplaySchedulesOnTheirOwnClient() {
        var first = TestFixture.create().atFixedTime(NOW)
                .givenSchedules(new Schedule("alarm", "a", NOW.plusSeconds(60)))
                .givenScheduledCommands(new Schedule("command", "b", NOW.plusSeconds(90)));
        var copy = first.async();
        assertEquals(2, copy.getFutureSchedules().size());
        assertEquals(2, first.getFutureSchedules().size());
        copy.whenExecuting(fc -> fc.messageScheduler().cancelSchedule("a"));
        assertEquals(2, first.getFutureSchedules().size());
    }

    @Test
    void copiesUseTheirOwnFactoryHandlersBeansAndSerializer() {
        var first = TestFixture.create(fc -> List.of(new Handler(fc)));
        var copy = first.withProductionUserProvider();
        first.withBean(new Name("first"));
        copy.withBean(new Name("copy"));
        copy.whenCommand("who").expectResult("copy");
        first.whenCommand("who").expectResult("first");
        assertNotSame(first.getFluxzero().serializer(), copy.getFluxzero().serializer());
    }

    record Name(String value) {}

    record Handler(Fluxzero owner) {
        @HandleCommand
        String handle(String command, @Autowired Name name) {
            assertSame(owner, Fluxzero.get());
            return name.value();
        }
    }
}
