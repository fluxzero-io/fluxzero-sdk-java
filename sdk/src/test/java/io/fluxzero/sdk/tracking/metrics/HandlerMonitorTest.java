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

package io.fluxzero.sdk.tracking.metrics;

import io.fluxzero.common.MessageType;
import io.fluxzero.common.api.Metadata;
import io.fluxzero.common.api.tracking.MessageBatch;
import io.fluxzero.common.handling.Handler;
import io.fluxzero.common.handling.HandlerInput;
import io.fluxzero.common.handling.HandlerInspector;
import io.fluxzero.common.handling.HandlerInvoker;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.common.Message;
import io.fluxzero.sdk.common.serialization.DeserializingMessage;
import io.fluxzero.sdk.configuration.DefaultFluxzero;
import io.fluxzero.sdk.publishing.GatewayException;
import io.fluxzero.sdk.publishing.MetricsGateway;
import io.fluxzero.sdk.test.TestFixture;
import io.fluxzero.sdk.tracking.ConsumerConfiguration;
import io.fluxzero.sdk.tracking.TrackSelf;
import io.fluxzero.sdk.tracking.Tracker;
import io.fluxzero.sdk.tracking.handling.HandleEvent;
import io.fluxzero.sdk.tracking.handling.LocalHandler;
import io.fluxzero.sdk.web.HandleGet;
import io.fluxzero.sdk.web.Path;
import io.fluxzero.sdk.web.WebRequest;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.isA;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class HandlerMonitorTest {

    @Test
    void preparedPolicyKeepsSelfHandlerDecisionMessageDependent() throws Exception {
        CapturingHandlerMonitor monitor = new CapturingHandlerMonitor();
        HandlerInvoker invoker = HandlerInvoker.noOp(
                SelfHandler.class, SelfHandler.class.getDeclaredMethod("handle"));
        var prepared = monitor.prepare(invoker);

        DeserializingMessage selfMessage = message(new SelfHandler());
        DeserializingMessage externalMessage = message("external");
        prepared.interceptHandling(ignored -> null, invoker).apply(selfMessage);
        prepared.interceptHandling(ignored -> null, invoker).apply(externalMessage);

        assertEquals(1, monitor.publishedMetrics);
    }

    @Test
    void preparedMonitorPreservesReusableHandlerMethod() {
        HandlerMonitor monitor = new HandlerMonitor();
        Handler<DeserializingMessage> handler = HandlerInspector.createHandler(
                new SelfHandler(), HandleEvent.class, List.of());
        Handler<DeserializingMessage> wrapped = monitor.wrap(handler);
        DeserializingMessage message = message("external");

        var method = wrapped.getHandlerMethodOrNull(message);

        assertNotNull(method);
        method.invoke(message);
    }

    @Test
    void subclassWithLegacyMetricsHookUsesInvokerPath() {
        CapturingHandlerMonitor monitor = new CapturingHandlerMonitor();
        Handler<DeserializingMessage> handler = HandlerInspector.createHandler(
                new SelfHandler(), HandleEvent.class, List.of());
        Handler<DeserializingMessage> wrapped = monitor.wrap(handler);
        DeserializingMessage message = message("external");

        var method = wrapped.getHandlerMethodOrNull(message);
        var invoker = wrapped.getInvokerOrNull(message);

        assertNull(method);
        assertNotNull(invoker);
        invoker.invoke();
        assertEquals(1, monitor.publishedMetrics);
    }

    @Test
    void preparedPolicyLogsExplicitlySelfTrackingHandler() throws Exception {
        CapturingHandlerMonitor monitor = new CapturingHandlerMonitor();
        HandlerInvoker invoker = HandlerInvoker.noOp(
                TrackedSelfHandler.class, TrackedSelfHandler.class.getDeclaredMethod("handle"));

        monitor.prepare(invoker).interceptHandling(ignored -> null, invoker)
                .apply(message(new TrackedSelfHandler()));

        assertEquals(1, monitor.publishedMetrics);
    }

    @Test
    void explicitLocalMetricsKeepPayloadHandlerOnMetricsPath() throws Exception {
        HandlerMonitor monitor = new HandlerMonitor();
        ExplicitlyMonitoredSelfHandler payload = new ExplicitlyMonitoredSelfHandler();
        HandlerInvoker invoker = HandlerInvoker.noOp(
                ExplicitlyMonitoredSelfHandler.class,
                ExplicitlyMonitoredSelfHandler.class.getDeclaredMethod("handle"));
        HandlerInput<DeserializingMessage> input = new HandlerInput<>() {
            @Override
            public Object getPayload() {
                return payload;
            }

            @Override
            public DeserializingMessage getMessage() {
                return message(payload);
            }
        };

        assertNull(monitor.prepareInput(invoker, input));
    }

    @Test
    void consumerNamespaceDoesNotChangeApplicationMetricsGateway() throws Exception {
        Fluxzero fluxzero = mock(Fluxzero.class);
        MetricsGateway applicationGateway = mock(MetricsGateway.class);
        when(fluxzero.metricsGateway()).thenReturn(applicationGateway);
        HandlerInvoker invoker = HandlerInvoker.noOp(
                SelfHandler.class, SelfHandler.class.getDeclaredMethod("handle"));
        DeserializingMessage message = message("external").putContext(
                ConsumerConfiguration.class, ConsumerConfiguration.builder()
                        .name("customer-consumer").namespace("customer").build());
        Fluxzero previous = Fluxzero.instance.get();
        try {
            Fluxzero.instance.set(fluxzero);
            new HandlerMonitor().prepare(invoker).interceptHandling(ignored -> null, invoker).apply(message);
        } finally {
            if (previous == null) {
                Fluxzero.instance.remove();
            } else {
                Fluxzero.instance.set(previous);
            }
        }

        verify(applicationGateway, never()).forNamespace(anyString());
    }

    @Test
    void automaticHeadUsesRequestMethodAndDeclaredPattern() {
        class Orders {
            @HandleGet("/orders/{id}")
            String order() {
                return "order";
            }
        }

        TestFixture.create(new Orders())
                .whenWebRequest(WebRequest.builder().method("HEAD").url("/orders/9").build())
                .<HandleMessageEvent>expectMetric(e -> "HEAD /orders/{id}".equals(e.getPayloadType()));
    }

    @Test
    void multiplePatternsUseRequestPathWithoutQuery() {
        class Products {
            @HandleGet({"/blue/{id}", "/red/{id}"})
            String product() {
                return "product";
            }
        }

        TestFixture.create(new Products()).whenGet("/red/3?token=secret")
                .<HandleMessageEvent>expectMetric(e -> "GET /red/3".equals(e.getPayloadType()));
    }

    @Test
    void metricOmitsInstanceSpecificPath() {
        class Seller {
            @Path
            final String prefix = "/seller/42";

            @HandleGet("items/{id}")
            String item() {
                return "item";
            }
        }

        TestFixture.create(new Seller()).whenGet("/seller/42/items/5")
                .<HandleMessageEvent>expectMetric(e -> "GET /items/{id}".equals(e.getPayloadType()));
    }

    @Test
    void completionKeepsItsOwnPatternAfterAPassiveHandlerMatches() {
        @LocalHandler(logMetrics = true)
        class Orders {
            final CompletableFuture<String> result = new CompletableFuture<>();

            @HandleGet("/orders/{id}")
            CompletableFuture<String> order() {
                return result;
            }
        }

        @LocalHandler(logMetrics = true)
        class Audit {
            @HandleGet(value = "/orders/{orderId}", passive = true)
            void observe() {
            }
        }

        var orders = new Orders();
        TestFixture.create(orders, new Audit()).whenApplying(fc -> {
            var response = fc.webRequestGateway().send(WebRequest.get("/orders/101").build());
            orders.result.complete("order");
            return response.join();
        }).<HandleMessageEvent>expectMetric(e -> "Audit".equals(e.getHandler())
                                               && "GET /orders/{orderId}".equals(e.getPayloadType()))
                .<CompleteMessageEvent>expectMetric(e -> "Orders".equals(e.getHandler())
                                                         && "GET /orders/{id}".equals(e.getPayloadType()));
    }

    @Test
    void completionResolvesConfiguredPathAgain() {
        @Path("${metrics.prefix}")
        class Reports {
            final CompletableFuture<String> result = new CompletableFuture<>();

            @HandleGet("reports/{id}")
            CompletableFuture<String> report() {
                return result;
            }
        }

        var reports = new Reports();
        var prefix = new AtomicReference<>("");
        var builder = DefaultFluxzero.builder().replacePropertySource(
                source -> key -> "metrics.prefix".equals(key) ? prefix.get() : source.get(key));
        TestFixture.create(builder, reports).whenApplying(fc -> {
            var response = fc.webRequestGateway().send(WebRequest.get("/reports/7").build());
            prefix.set("/archive");
            reports.result.complete("report");
            return response.join();
        }).<HandleMessageEvent>expectMetric(e -> "GET /reports/{id}".equals(e.getPayloadType()) && !e.isCompleted())
                .<CompleteMessageEvent>expectMetric(e -> "GET /archive/reports/{id}".equals(e.getPayloadType()));
    }

    @Test
    void asyncCompletionRestoresRequestContext() {
        Fluxzero fluxzero = mock(Fluxzero.class);
        MetricsGateway applicationGateway = mock(MetricsGateway.class);
        when(fluxzero.metricsGateway()).thenReturn(applicationGateway);
        CompletableFuture<Void> handlerResult = new CompletableFuture<>();
        Handler<DeserializingMessage> handler = HandlerInspector.createHandler(
                new AsyncHandler(handlerResult), HandleEvent.class, List.of());
        Handler<DeserializingMessage> wrapped = new HandlerMonitor().wrap(handler);
        DeserializingMessage message = message("external");

        Fluxzero.instance.set(fluxzero);
        try {
            wrapped.getHandlerMethodOrNull(message).invoke(message);
        } finally {
            Fluxzero.instance.remove();
        }

        handlerResult.complete(null);

        verify(applicationGateway).publish(isA(CompleteMessageEvent.class), isA(Metadata.class));
        assertNull(Fluxzero.instance.get());
    }

    @Test
    void shutdownSkipsLateHandlerCompletionAndBatchMetrics() throws Exception {
        var metrics = new ArrayList<Object>();
        var app = TestFixture.create(DefaultFluxzero.builder().addDispatchInterceptor((message, type, topic) -> {
            metrics.add(message.getPayload());
            return message;
        }, MessageType.METRICS)).getFluxzero();
        var result = new CompletableFuture<Void>();
        var invoker = HandlerInvoker.noOp(SelfHandler.class, SelfHandler.class.getDeclaredMethod("handle"));
        var monitor = new HandlerMonitor();
        var batch = new MessageBatch(new int[]{0, 1}, List.of(new Message("event").serialize(app.serializer())),
                                     1L, null, true);
        var config = ConsumerConfiguration.builder().name("test").build();
        var tracker = new Tracker("id", MessageType.EVENT, null, config, batch);
        app.execute(fc -> new TrackerMonitor().intercept(ignored -> {
            monitor.interceptHandling(m -> result, invoker).apply(message("first"));
            monitor.interceptHandling(m -> {
                fc.close(true);
                return null;
            }, invoker).apply(message("last"));
            result.complete(null);
        }, tracker).accept(batch));

        assertEquals(List.of(HandleMessageEvent.class), metrics.stream().map(Object::getClass).toList());
        assertThrows(GatewayException.class, () -> app.metricsGateway().publish(metrics.getFirst()));
    }

    private static DeserializingMessage message(Object payload) {
        return new DeserializingMessage(new Message(payload), MessageType.EVENT, null);
    }

    private static class CapturingHandlerMonitor extends HandlerMonitor {
        private int publishedMetrics;

        @Override
        protected void publishMetrics(HandlerInvoker invoker, DeserializingMessage message,
                                      boolean exceptionalResult, Instant start, Object result) {
            publishedMetrics++;
        }

    }

    private static class SelfHandler {
        @HandleEvent
        void handle() {
        }
    }

    private record AsyncHandler(CompletableFuture<Void> result) {
        @HandleEvent
        CompletionStage<Void> handle() {
            return result;
        }
    }

    @LocalHandler(logMetrics = true)
    private static class ExplicitlyMonitoredSelfHandler {
        @HandleEvent
        void handle() {
        }
    }

    @TrackSelf
    private static class TrackedSelfHandler {
        @HandleEvent
        void handle() {
        }
    }
}
