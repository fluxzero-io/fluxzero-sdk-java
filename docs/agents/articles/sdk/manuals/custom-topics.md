# Messages on a topic of your own

`io.fluxzero.sdk.tracking.handling.HandleCustom`

## Purpose

Commands, events and queries cover the messages of the application itself. Some messages are of another kind:
stock reports that a warehouse sends all day, or signals for one external system. Mixed with the events of the
application they would be replayed and retained with them. A custom topic is a message log of its own, with its
own handlers, positions and retention.

## Publish and handle

```java
public record StockLevelReported(String sku, int level) {
}

Fluxzero.get().customGateway("warehouse").sendAndForget(new StockLevelReported("lamp", 4));
```

```java
public class StockView {
    @HandleCustom("warehouse")
    void handle(StockLevelReported report) {
        ...
    }
}
```

The topic is a name. A handler gets the messages of the topic in its annotation and of no other topic, and an
`@HandleEvent` method does not get them at all.

| Need | Use |
| --- | --- |
| Publish a message | `Fluxzero.get().customGateway(topic).sendAndForget(payload)` |
| Ask something and wait for the answer | A payload that implements `Request<R>`, sent with `sendAndWait(payload)` |
| Handle the messages of a topic | `@HandleCustom(topic)` |
| Answer a request | An `@HandleCustom(topic)` method that returns the answer |

## In a test

```java
TestFixture.create(new Warehouse())
        .whenCommand("/ordering/place-order.json")
        .expectCustom("warehouse", "/stock/stock-level-reported.json");

TestFixture.create(new StockView())
        .whenCustom("warehouse", new GetStockLevel("lamp"))
        .expectResult(7);
```

`givenCustom(topic, ...)` gives messages of a topic before the `when`, and `expectNoCustomLike` checks that something
was not published.

## Options

- **A consumer of its own.** `@Consumer` on the handler class gives the topic its own position and pace; see
  `/docs/sdk/manuals/consumers`.
- **Listen without answering.** `@HandleCustom(value = "warehouse", passive = true)` gets requests without its
  result being the answer. A request with only a passive handler is not answered and times out.
- **Retention.** A custom topic can keep its messages shorter or longer than other messages; see
  `/docs/sdk/messages/custom-topics`.

## Edge cases

- **A request that no handler answers** fails after its timeout with a `TimeoutException`.
- **One name everywhere.** Publication, handlers and positions use the exact name. Keep it in one constant: a
  typo is another topic, and nothing fails.
- **Deleting the topic** deletes its messages and the positions of its consumers.

## Do not

| Do not | Use instead |
| --- | --- |
| Use a custom topic for what the application decides or what happened in it | A command or an event |
| Write the topic name in every publisher and handler | One constant |
| Use a custom topic for measurements | `Fluxzero.publishMetrics`; see `/docs/sdk/manuals/metrics` |
| Handle a custom topic with `@HandleEvent` | `@HandleCustom(topic)` |

## Types

```java
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.tracking.handling.HandleCustom;
import io.fluxzero.sdk.tracking.handling.Request;
```

## More

Names, retention and replay are in `/docs/sdk/messages/custom-topics`.
