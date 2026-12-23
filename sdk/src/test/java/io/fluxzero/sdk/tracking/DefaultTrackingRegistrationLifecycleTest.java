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
import io.fluxzero.common.application.SimplePropertySource;
import io.fluxzero.common.api.tracking.ConsumerFilter;
import io.fluxzero.common.handling.Handler;
import io.fluxzero.common.handling.HandlerInvoker;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.common.serialization.DeserializingMessage;
import io.fluxzero.sdk.common.serialization.jackson.JacksonSerializer;
import io.fluxzero.sdk.configuration.DefaultFluxzero;
import io.fluxzero.sdk.configuration.client.LocalClient;
import io.fluxzero.sdk.publishing.ResultGateway;
import io.fluxzero.sdk.tracking.handling.HandlerFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mock;

/** Uses the public registration API and tracker extension point without threads, transports or sleeps. */
class DefaultTrackingRegistrationLifecycleTest {

    @Test
    void failedActivationCancelsEarlierConsumersInReverseOrderAndKeepsTheOriginalFailure() {
        try (Fluxzero app = application(); TestTracking tracking = new TestTracking()) {
            tracking.failActivation = 3;
            tracking.failCancellation = true;
            var failure = assertThrows(IllegalStateException.class, () -> tracking.start(app, handlers()));
            assertSame(tracking.activationFailure, failure);
            assertEquals(3, tracking.activations);
            assertEquals(tracking.started.reversed(), tracking.cancelled);
            assertTrue(tracking.active.isEmpty());
            assertEquals(1, failure.getSuppressed().length);
            assertSame(tracking.cleanupFailures.getFirst(), failure.getSuppressed()[0]);
            assertSame(tracking.cleanupFailures.get(1), failure.getSuppressed()[0].getSuppressed()[0]);

            tracking.failActivation = 0;
            tracking.failCancellation = false;
            Registration restarted = tracking.start(app, handlers());
            assertEquals(3, tracking.active.size());
            tracking.latestHandlers.values().forEach(active -> assertEquals(1, active.size()));
            restarted.cancel();
            assertTrue(tracking.active.isEmpty());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void cancellationAttemptsEveryConsumerAndAllowsCleanReregistration(boolean error) {
        try (Fluxzero app = application(); TestTracking tracking = new TestTracking()) {
            tracking.failCancellation = true;
            tracking.cancellationError = error;
            Registration registration = tracking.start(app, handlers());
            var failure = assertThrows(Throwable.class, registration::cancel);
            assertSame(tracking.cleanupFailures.getFirst(), failure);
            assertEquals(tracking.started, tracking.cancelled);
            assertEquals(2, failure.getSuppressed().length);
            assertEquals(tracking.cleanupFailures.subList(1, 3), List.of(failure.getSuppressed()));
            assertTrue(tracking.active.isEmpty());
            registration.cancel();
            assertEquals(3, tracking.cancelled.size());

            tracking.failCancellation = false;
            Registration restarted = tracking.start(app, handlers());
            tracking.latestHandlers.values().forEach(active -> assertEquals(1, active.size()));
            restarted.cancel();
            assertTrue(tracking.active.isEmpty());
        }
    }

    @Test
    void failureOnALaterTopicReleasesEarlierTopicsAndRestartsWithoutStaleHandlers() {
        try (Fluxzero app = application(); TestTracking tracking = new TestTracking()) {
            tracking.topics = List.of("first", "second", "third");
            tracking.failActivation = 3;
            tracking.failCancellation = true;
            var failure = assertThrows(IllegalStateException.class,
                    () -> tracking.start(app, List.of(new NamedHandler("a"))));
            assertSame(tracking.activationFailure, failure);
            assertEquals(List.of("a:second", "a:first"), tracking.cancelled);
            assertTrue(tracking.active.isEmpty());
            assertSame(tracking.cleanupFailures.getFirst(), failure.getSuppressed()[0]);

            tracking.failActivation = 0;
            tracking.failCancellation = false;
            Registration restarted = tracking.start(app, List.of(new NamedHandler("a")));
            assertEquals(3, tracking.active.size());
            tracking.latestHandlers.values().forEach(active -> assertEquals(1, active.size()));
            restarted.cancel();
            assertTrue(tracking.active.isEmpty());
        }
    }

    @Test
    void failedAdditionalTopicPreservesTheExistingRegistrationAndItsReference() {
        try (Fluxzero app = application(); TestTracking tracking = new TestTracking()) {
            var original = new NamedHandler("a");
            Registration existing = tracking.start(app, List.of(original));
            tracking.topics = List.of("first", "second");
            tracking.failActivation = 2;
            assertSame(tracking.activationFailure, assertThrows(IllegalStateException.class,
                    () -> tracking.start(app, List.of(new NamedHandler("a")))));
            assertEquals(Set.of("a:first"), tracking.active);
            assertTrue(tracking.cancelled.isEmpty(), "Rollback must not stop another registration's topic");
            assertEquals(List.of(original), tracking.latestHandlers.get("a:first"));

            tracking.failActivation = 0;
            tracking.topics = List.of("first");
            Registration replacement = tracking.start(app, List.of(new NamedHandler("a")));
            assertEquals(2, tracking.latestHandlers.get("a:first").size());
            replacement.cancel();
            assertTrue(tracking.cancelled.isEmpty());
            assertEquals(List.of(original), tracking.latestHandlers.get("a:first"));
            existing.cancel();
            assertEquals(List.of("a:first"), tracking.cancelled);
        }
    }

    @Test
    void cancellingOneRegistrationOfTheSameHandlerKeepsTheOtherOccurrence() {
        try (Fluxzero app = application(); TestTracking tracking = new TestTracking()) {
            var handler = new NamedHandler("a");
            Registration first = tracking.start(app, List.of(handler));
            Registration second = tracking.start(app, List.of(handler));
            assertEquals(2, tracking.latestHandlers.get("a:first").size());
            first.cancel();
            first.cancel();
            assertTrue(tracking.cancelled.isEmpty());
            assertEquals(List.of(handler), tracking.latestHandlers.get("a:first"));
            second.cancel();
            assertEquals(List.of("a:first"), tracking.cancelled);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void cancellingEitherGroupPreservesTheOtherGroupsHandlerOrder(boolean cancelFirst) {
        try (Fluxzero app = application(); TestTracking tracking = new TestTracking()) {
            var a = new NamedHandler("a");
            var b = new NamedHandler("a");
            Registration first = tracking.start(app, List.of(a, b));
            Registration second = tracking.start(app, List.of(a));
            var active = tracking.latestHandlers.get("a:first");
            assertEquals(List.of(a, b, a), active);

            Registration cancelled = cancelFirst ? first : second;
            cancelled.cancel();
            cancelled.cancel();
            assertEquals(cancelFirst ? List.of(a) : List.of(a, b), active);
            assertTrue(tracking.cancelled.isEmpty());

            (cancelFirst ? second : first).cancel();
            assertTrue(tracking.active.isEmpty());
            assertEquals(List.of("a:first"), tracking.cancelled);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void repeatedHandlersInDifferentGroupPositionsKeepTheirOriginalOrder(boolean cancelFirst) {
        try (Fluxzero app = application(); TestTracking tracking = new TestTracking()) {
            var a = new NamedHandler("a");
            var b = new NamedHandler("a");
            var c = new NamedHandler("a");
            Registration first = tracking.start(app, List.of(a, b));
            Registration second = tracking.start(app, List.of(c, a));
            var active = tracking.latestHandlers.get("a:first");
            assertEquals(List.of(a, b, c, a), active);

            (cancelFirst ? first : second).cancel();
            assertEquals(cancelFirst ? List.of(c, a) : List.of(a, b), active);
            assertTrue(tracking.cancelled.isEmpty());

            Registration third = tracking.start(app, List.of(b, a));
            assertEquals(cancelFirst ? List.of(c, a, b, a) : List.of(a, b, b, a), active);
            (cancelFirst ? second : first).cancel();
            assertEquals(List.of(b, a), active);
            third.cancel();
            assertTrue(tracking.active.isEmpty());
            assertEquals(List.of("a:first"), tracking.cancelled);
        }
    }

    @Test
    void failedAdditionalTopicRestoresTheExistingGroupsHandlerOrder() {
        try (Fluxzero app = application(); TestTracking tracking = new TestTracking()) {
            var a = new NamedHandler("a");
            var b = new NamedHandler("a");
            Registration existing = tracking.start(app, List.of(a, b));
            var active = tracking.latestHandlers.get("a:first");
            tracking.topics = List.of("first", "second");
            tracking.failActivation = 2;

            assertSame(tracking.activationFailure, assertThrows(IllegalStateException.class,
                    () -> tracking.start(app, List.of(a))));
            assertEquals(List.of(a, b), active);
            assertEquals(Set.of("a:first"), tracking.active);
            assertTrue(tracking.cancelled.isEmpty());

            tracking.topics = List.of("first");
            tracking.failActivation = 0;
            Registration replacement = tracking.start(app, List.of(b, a));
            assertEquals(List.of(a, b, b, a), active);
            replacement.cancel();
            assertEquals(List.of(a, b), active);
            existing.cancel();
            assertTrue(tracking.active.isEmpty());
            assertEquals(List.of("a:first"), tracking.cancelled);
        }
    }

    @Test
    void closingTrackingCancelsSeparatelyRegisteredGroupsAfterTheFirstFailure() {
        try (Fluxzero app = application()) {
            TestTracking tracking = new TestTracking();
            boolean closing = false;
            try {
                tracking.start(app, List.of(new NamedHandler("a")));
                tracking.start(app, List.of(new NamedHandler("b")));
                tracking.failCancellation = true;
                tracking.failCancellationOnce = true;
                closing = true;
                var failure = assertThrows(IllegalStateException.class, tracking::close);
                assertSame(tracking.cleanupFailures.getFirst(), failure);
                assertEquals(List.of("a:first", "b:first"), tracking.cancelled);
                assertTrue(tracking.active.isEmpty());
                assertEquals(1, tracking.cleanupFailures.size());
            } finally {
                if (!closing) { tracking.close(); }
            }
        }
    }

    @Test
    void failingBlueprintRefreshRestoresTheExistingHandlersAndProjection() {
        try (Fluxzero app = application(); TestTracking tracking = new TestTracking(true)) {
            Registration original = tracking.start(app, List.of(new FilteredHandler("first")));
            var blueprint = tracking.configurations.get("a:first").getConsumerBlueprint();
            var failure = new IllegalStateException("filter activation failed");
            Registration listener = blueprint.observe(filter -> {
                if (filter.payloadTypes().stream().anyMatch(type -> type.name().equals("second"))) {
                    throw failure;
                }
            });
            assertSame(failure, assertThrows(IllegalStateException.class,
                    () -> tracking.start(app, List.of(new FilteredHandler("second")))));
            assertEquals(1, tracking.latestHandlers.get("a:first").size());
            assertEquals(List.of("first"), blueprint.getFilter().payloadTypes().stream()
                    .map(ConsumerFilter.PayloadType::name).toList());
            assertTrue(tracking.cancelled.isEmpty());
            listener.cancel();
            Registration replacement = tracking.start(app, List.of(new FilteredHandler("second")));
            assertEquals(2, tracking.latestHandlers.get("a:first").size());
            replacement.cancel();
            assertEquals(List.of("first"), blueprint.getFilter().payloadTypes().stream()
                    .map(ConsumerFilter.PayloadType::name).toList());
            original.cancel();
        }
    }

    @Test
    void failedCancellationRemovesTheBlueprintBeforeReregistration() {
        try (Fluxzero app = application(); TestTracking tracking = new TestTracking(true)) {
            Registration original = tracking.start(app, List.of(new FilteredHandler("first")));
            var previous = tracking.configurations.get("a:first").getConsumerBlueprint();
            tracking.failCancellation = true;
            assertThrows(IllegalStateException.class, original::cancel);
            tracking.failCancellation = false;
            Registration replacement = tracking.start(app, List.of(new FilteredHandler("second")));
            var next = tracking.configurations.get("a:first").getConsumerBlueprint();
            assertNotSame(previous, next);
            assertEquals(List.of("second"), next.getFilter().payloadTypes().stream()
                    .map(ConsumerFilter.PayloadType::name).toList());
            replacement.cancel();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void equalHandlerObjectsKeepIndependentRegistrationLifecycles(boolean topicsInitiallyPresent) {
        try (Fluxzero app = application(); TestTracking tracking = new TestTracking()) {
            if (!topicsInitiallyPresent) { tracking.topics = List.of(); }
            var firstHandler = new EqualHandler();
            var secondHandler = new EqualHandler();
            Registration first = tracking.start(app, List.of(firstHandler));
            Registration second = tracking.start(app, List.of(secondHandler));
            second.cancel();
            tracking.topics = List.of("first");
            Registration third = tracking.start(app, List.of(new NamedHandler("a")));
            var active = tracking.latestHandlers.get("a:first");
            assertEquals(2, active.size());
            assertSame(firstHandler, active.getFirst(), "Cancellation must remove the exact registered object");
            first.cancel();
            assertEquals(1, active.size());
            third.cancel();
        }
    }

    static class EqualHandler extends NamedHandler {
        EqualHandler() { super("a"); }
        @Override public boolean equals(Object other) { return other instanceof EqualHandler; }
        @Override public int hashCode() { return 1; }
    }

    private static Fluxzero application() {
        return DefaultFluxzero.builder().disableKeepalive().disableShutdownHook()
                .replacePropertySource(ignored -> new SimplePropertySource(Map.of())).build(LocalClient.newInstance());
    }

    private static List<NamedHandler> handlers() {
        return List.of(new NamedHandler("a"), new NamedHandler("b"), new NamedHandler("c"));
    }

    static class NamedHandler implements Handler<DeserializingMessage> {
        final String consumer;

        NamedHandler(String consumer) { this.consumer = consumer; }
        @Override public Class<?> getTargetClass() { return NamedHandler.class; }
        @Override public Optional<HandlerInvoker> getInvoker(DeserializingMessage message) { return Optional.empty(); }
    }

    static class FilteredHandler extends NamedHandler {
        final String payloadType;
        FilteredHandler(String payloadType) { super("a"); this.payloadType = payloadType; }
        @Override public ConsumerFilter getConsumerFilter() {
            return ConsumerFilter.select(null, 0, ConsumerFilter.VERSION, null,
                    List.of(new ConsumerFilter.PayloadType(payloadType, null)), null, List.of());
        }
    }

    static class TestTracking extends DefaultTracking {
        final IllegalStateException activationFailure = new IllegalStateException("activation failed");
        final List<String> started = new ArrayList<>();
        final List<String> cancelled = new ArrayList<>();
        final List<Throwable> cleanupFailures = new ArrayList<>();
        final Set<String> active = new HashSet<>();
        final Map<String, List<Handler<DeserializingMessage>>> latestHandlers = new HashMap<>();
        final Map<String, ConsumerConfiguration> configurations = new HashMap<>();
        List<String> topics = List.of("first");
        int activations;
        int failActivation;
        boolean failCancellation;
        boolean failCancellationOnce;
        boolean cancellationError;

        TestTracking() {
            this(false);
        }

        TestTracking(boolean filtering) {
            super(MessageType.EVENT, mock(ResultGateway.class),
                  List.of(config("a", filtering), config("b", filtering), config("c", filtering)),
                  List.of(), new JacksonSerializer(), mock(HandlerFactory.class, CALLS_REAL_METHODS));
        }

        private static ConsumerConfiguration config(String name, boolean filtering) {
            return ConsumerConfiguration.builder().name(name)
                    .handlerFilter(target -> target instanceof NamedHandler handler && handler.consumer.equals(name))
                    .consumerFiltering(filtering)
                    .build();
        }

        @Override protected Set<String> trackingTopics(List<Handler<DeserializingMessage>> handlers) {
            return new LinkedHashSet<>(topics);
        }

        @Override protected Registration startTracking(ConsumerConfiguration configuration,
                List<Handler<DeserializingMessage>> handlers, String topic, Fluxzero fluxzero) {
            if (++activations == failActivation) { throw activationFailure; }
            String key = configuration.getName() + ":" + topic;
            configurations.put(key, configuration);
            started.add(key);
            active.add(key);
            latestHandlers.put(key, handlers);
            return () -> {
                cancelled.add(key);
                active.remove(key);
                if (failCancellation) {
                    if (failCancellationOnce) { failCancellation = false; }
                    Throwable failure = cancellationError ? new AssertionError("cleanup " + key)
                            : new IllegalStateException("cleanup " + key);
                    cleanupFailures.add(failure);
                    if (failure instanceof Error e) { throw e; }
                    throw (RuntimeException) failure;
                }
            };
        }
    }
}
