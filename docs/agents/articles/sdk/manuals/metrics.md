# Publish and handle metrics

`io.fluxzero.sdk.tracking.handling.HandleMetrics`

## Purpose

Metrics are technical messages about how your application works: its consumers, handlers, searches and the rest.
They are there to see, live or afterwards, how and what happened, for example which handler is slow or whether a
consumer keeps up. Fluxzero publishes them itself for every handled message and every other interaction with the
Runtime, so an application rarely needs metrics of its own. Publish one only when whoever runs the application must
see a fact that the built-in metrics do not show. Metrics have their own log, are kept for a short time, and no
business rule may depend on them.

## Publish after a change

```java
public record OrderPlacedMetric(OrderId orderId, int amount) {
}

public class OrderMetrics {
    @HandleEvent
    void handle(PlaceOrder event) {
        Fluxzero.publishMetrics(new OrderPlacedMetric(event.orderId(), event.amount()));
    }
}
```

An event handler publishes only what has happened. Handle metrics with `@HandleMetrics`, for example to pass them
on to a monitoring system:

```java
public class MetricsSink {
    @HandleMetrics
    void handle(OrderPlacedMetric metric) {
        ...
    }
}
```

| Need | Use |
| --- | --- |
| Publish a metric | `Fluxzero.publishMetrics(payload)` |
| Handle metrics | `@HandleMetrics` with the metric type as parameter |
| See how long handlers take | The built-in `HandleMessageEvent`, published for every handled message |
| See how a consumer keeps up | The built-in `ProcessBatchEvent`, published for every batch |
| Publish no metrics from a consumer | `@Consumer(handlerInterceptors = DisableMetrics.class)` |

## In a test

```java
TestFixture.create(new OrderMetrics())
        .whenCommand("/ordering/place-order.json")
        .expectMetrics(new OrderPlacedMetric(new OrderId("o1"), 3));
```

`expectNoMetricsLike(OrderPlacedMetric.class)` checks that a metric is not published. `expectNoMetrics()` almost
always fails, because Fluxzero publishes its own metrics for every handled message.

## Edge cases

- **A metric does not wait for the outcome.** A metric published in a command handler that then fails is still
  published. Publish from a handler of the event when the metric must mean that something happened.
- **Not in `@Apply`.** A Model that is not in the cache, for example after a restart, is rebuilt by running its
  stored events through `@Apply` again. A metric that your `@Apply` publishes is then published again for every
  stored event. Loading a Model publishes no metric of its own.
- **Short retention.** The metrics log is kept for a short time. Pass on what must be kept longer.
- **Values that must stay private** do not belong in a metric; use IDs and counts.

## Do not

| Do not | Use instead |
| --- | --- |
| Let a handler decide something on a metric | A command or an event |
| Publish a metric from `@Apply` or before a command succeeds | A handler of the event |
| Use `expectNoMetrics()` in a test | `expectNoMetricsLike(MyMetric.class)` |
| Count handled messages yourself | The built-in `HandleMessageEvent` |

## Types

```java
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.tracking.handling.HandleMetrics;
import io.fluxzero.sdk.tracking.metrics.DisableMetrics;
```

## More

`/docs/sdk/metrics` describes custom metrics and `/docs/sdk/metrics/built-in` every built-in metric and its
fields.
