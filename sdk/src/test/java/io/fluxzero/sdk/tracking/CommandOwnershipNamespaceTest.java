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
package io.fluxzero.sdk.tracking;

import io.fluxzero.common.MessageType;
import io.fluxzero.common.Registration;
import io.fluxzero.common.handling.Handler;
import io.fluxzero.common.handling.HandlerInvoker;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.common.Message;
import io.fluxzero.sdk.common.serialization.DeserializingMessage;
import io.fluxzero.sdk.configuration.DefaultFluxzero;
import io.fluxzero.sdk.configuration.client.LocalClient;
import io.fluxzero.sdk.modeling.EntityId;
import io.fluxzero.sdk.modeling.Model;
import io.fluxzero.sdk.persisting.eventsourcing.Apply;
import io.fluxzero.sdk.tracking.handling.HandleCommand;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

/** Checks production tracking admission without starting trackers or waiting for missing command responses. */
class CommandOwnershipNamespaceTest {

    @Test
    void registrationReservesTheCommandEvenWhenTheConsumerExcludesIt() {
        try (Fluxzero app = DefaultFluxzero.builder().build(LocalClient.newInstance())) {
            app.execute(fc -> {
                List<Prepared> prepared = observe(fc, CreateItem.class, new ExcludedOwner());
                Prepared automatic = find(prepared, CreateItem.class);
                Prepared explicit = find(prepared, ExcludedOwner.class);
                DeserializingMessage message = message(fc);

                assertFalse(Pattern.matches(explicit.consumer().getTypeFilter(), CreateItem.class.getName()),
                            "The explicit consumer will never receive this wire type");
                assertNotNull(explicit.handler().getInvokerOrNull(message),
                              "Its Java method matches; only consumer admission excludes it");
                assertNull(automatic.handler().getInvokerOrNull(message),
                           "Registration reserves the command independently of consumer admission");
            });
        }
    }

    @Test
    void explicitAndInheritedApplicationNamespacesHaveTheSameOwner() {
        try (Fluxzero app = DefaultFluxzero.builder().build(LocalClient.newInstance())) {
            app.execute(fc -> {
                List<Prepared> prepared = observe(fc, CreateItem.class, new NamespacedOwner());
                Prepared automatic = find(prepared, CreateItem.class);
                Prepared explicit = find(prepared, NamespacedOwner.class);
                DeserializingMessage message = message(fc);

                assertNull(automatic.consumer().getNamespace());
                assertEquals("public", explicit.consumer().getNamespace());
                assertEquals(fc.client().forNamespace(automatic.consumer().getNamespace()).namespace(),
                             fc.client().forNamespace(explicit.consumer().getNamespace()).namespace(),
                             "Both consumers read the same namespace on the same client");
                assertNotNull(explicit.handler().getInvokerOrNull(message));
                assertNull(automatic.handler().getInvokerOrNull(message),
                           "The explicit handler owns this command in the effective application namespace");
            });
        }
    }

    @Test
    void namedApplicationNamespaceIsInheritedAndPublicRemainsSeparate() {
        LocalClient client = new LocalClient(Duration.ofMinutes(5), "tenant", null, null) {};
        try (Fluxzero app = DefaultFluxzero.builder().build(client)) {
            app.execute(fc -> {
                List<Prepared> publicOwner = observe(fc, CreateItem.class, new NamespacedOwner());
                assertNotNull(find(publicOwner, CreateItem.class).handler().getInvokerOrNull(message(fc)),
                              "Public namespace must not reserve commands in the tenant application");
                observe(fc, new TenantOwner());
                assertNull(find(publicOwner, CreateItem.class).handler().getInvokerOrNull(message(fc)),
                           "Explicit tenant and inherited tenant select the same namespace");
            });
        }
    }

    @Consumer(name = "tenant-owner", namespace = "tenant")
    static class TenantOwner {
        @HandleCommand void handle(CreateItem command) {}
    }

    private static List<Prepared> observe(Fluxzero app, Object... handlers) {
        List<Prepared> result = new ArrayList<>();
        ((DefaultTracking) app.tracking(MessageType.COMMAND)).observeConsumers(
                app, List.of(handlers), (configuration, prepared) -> {
                    prepared.forEach(handler -> result.add(new Prepared(configuration, handler.handler())));
                    return Registration.noOp();
                });
        // observeConsumers registers its cleanup with tracking shutdown, which app.close() performs.
        return result;
    }

    private static Prepared find(List<Prepared> prepared, Class<?> type) {
        List<Prepared> matches = prepared.stream().filter(p -> p.handler().getTargetClass() == type).toList();
        assertEquals(1, matches.size(), "Expected one prepared tracking handler for " + type.getName());
        return matches.getFirst();
    }

    private static DeserializingMessage message(Fluxzero app) {
        return new DeserializingMessage(new Message(new CreateItem("item")), MessageType.COMMAND, app.serializer());
    }

    private record Prepared(ConsumerConfiguration consumer, Handler<DeserializingMessage> handler) {}

    @Model(searchable = false)
    record Item(@EntityId String itemId) {}

    record CreateItem(String itemId) {
        @Apply Item apply() { return new Item(itemId); }
    }

    @Consumer(name = "excluded-owner", typeFilter = "(?!)")
    static class ExcludedOwner {
        @HandleCommand void handle(CreateItem command) {}
    }

    @Consumer(name = "namespaced-owner", namespace = "public")
    static class NamespacedOwner {
        @HandleCommand void handle(CreateItem command) {}
    }
}
