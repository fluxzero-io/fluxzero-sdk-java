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

package io.fluxzero.sdk.modeling;

import io.fluxzero.common.MessageType;
import io.fluxzero.common.api.Metadata;
import io.fluxzero.common.handling.Handler;
import io.fluxzero.common.handling.HandlerInvoker;
import io.fluxzero.sdk.common.Message;
import io.fluxzero.sdk.common.serialization.DeserializingMessage;
import io.fluxzero.sdk.tracking.handling.Association;
import io.fluxzero.sdk.tracking.handling.HandleEvent;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Parameter;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertFalse;

class GraphChangeHandlerDecoratorTest {

    private static class AllowedGraphHandler {
        @HandleEvent(allowedClasses = String.class)
        void handle(Graph<Root> graph) {}
    }

    @Test
    void restoresPayloadSelectionAfterNestedAndFailingCustomHandlers() throws Exception {
        Parameter outerParameter = GraphOnlyHandler.class.getDeclaredMethod("handle", Graph.class).getParameters()[0];
        Parameter innerParameter = AllowedGraphHandler.class.getDeclaredMethod("handle", Graph.class).getParameters()[0];
        var failure = new IllegalStateException("selection failed");
        Handler<DeserializingMessage> inner = GraphChangeHandlerDecorator.wrapGraphChanges(new Handler<>() {
            @Override public Class<?> getTargetClass() { return AllowedGraphHandler.class; }
            @Override public Optional<HandlerInvoker> getInvoker(DeserializingMessage message) {
                assertTrue(GraphChangeHandlerDecorator.excludedFromPayloadSelection(innerParameter));
                assertFalse(GraphChangeHandlerDecorator.excludedFromPayloadSelection(outerParameter));
                throw failure;
            }
        }, MessageType.EVENT);
        Handler<DeserializingMessage> outer = GraphChangeHandlerDecorator.wrapGraphChanges(new Handler<>() {
            @Override public Class<?> getTargetClass() { return GraphOnlyHandler.class; }
            @Override public Optional<HandlerInvoker> getInvoker(DeserializingMessage message) {
                assertTrue(GraphChangeHandlerDecorator.excludedFromPayloadSelection(outerParameter));
                assertSame(failure, assertThrows(IllegalStateException.class, () -> inner.getInvokerOrNull(message)));
                assertTrue(GraphChangeHandlerDecorator.excludedFromPayloadSelection(outerParameter));
                assertFalse(GraphChangeHandlerDecorator.excludedFromPayloadSelection(innerParameter));
                throw failure;
            }
        }, MessageType.EVENT);
        var event = new DeserializingMessage(new Message("ordinary"), MessageType.EVENT, null);
        assertSame(failure, assertThrows(IllegalStateException.class, () -> outer.getInvokerOrNull(event)));
        assertFalse(GraphChangeHandlerDecorator.excludedFromPayloadSelection(outerParameter));
        assertFalse(GraphChangeHandlerDecorator.excludedFromPayloadSelection(innerParameter));
    }

    @Test
    void leavesQualifiedMultipleAndPayloadSelectionsUntouched() {
        for (Class<?> type : new Class<?>[]{QualifiedHandler.class, MultipleGraphsHandler.class,
                PayloadContextHandler.class, MetadataOnlyHandler.class}) {
            Handler<DeserializingMessage> source = handler(type);
            assertSame(source, GraphChangeHandlerDecorator.wrapGraphChanges(source, MessageType.EVENT));
        }
    }

    private static class QualifiedHandler {
        @HandleEvent
        void handle(Metadata metadata, @Association("rootId") Graph<Root> graph) {}
    }

    private static class MultipleGraphsHandler {
        @HandleEvent
        void handle(Graph<Root> first, Metadata metadata, Graph<Root> second) {}
    }

    private static class PayloadContextHandler {
        @HandleEvent
        void handle(Metadata metadata, PayloadWithoutModelIdentity payload, Graph<Root> graph) {}
    }

    private static class MetadataOnlyHandler {
        @HandleEvent
        void handle(Metadata metadata, Message message) {}
    }

    private static Handler<DeserializingMessage> handler(Class<?> targetClass) {
        return new Handler<>() {
            @Override
            public Class<?> getTargetClass() {
                return targetClass;
            }

            @Override
            public Optional<HandlerInvoker> getInvoker(
                    DeserializingMessage message) {
                return Optional.empty();
            }
        };
    }

    private record PayloadWithoutModelIdentity() {
    }

    @Model(searchable = false)
    private record Root(@EntityId String id) {
    }

    private static class GraphOnlyHandler {
        @HandleEvent
        void handle(Graph<Root> graph) {
        }
    }
}
