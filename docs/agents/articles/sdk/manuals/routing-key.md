# Handle messages about one thing in order

`io.fluxzero.sdk.publishing.routing.RoutingKey`

## Purpose

A consumer handles messages in several threads at the same time: the `threads` of `@Consumer`, times every running
instance of the application. During a deployment there are at least two instances, so assume every consumer has
more than one thread. Messages with the same routing key always go to the same thread, one after the other, so
messages about one thing are handled in the order they were sent.
The commands and events of a Model get the Model ID as their key without anything. `@RoutingKey` gives other
messages a key.

## A key on a field

```java
public record StockMoved(@RoutingKey String sku, int quantity) {
}

@Consumer(name = "stock-ledger", threads = 4)
public class StockLedger {
    @HandleEvent
    void handle(StockMoved event) {
        ...
    }
}
```

The movements of one SKU are handled by one thread, in order; the four threads share the SKUs. Without the key the
movements of one SKU are spread over the threads and can be handled in another order.

| Need | Use |
| --- | --- |
| A key from a field or getter of the payload | `@RoutingKey` on it |
| A key from a property, also a nested one | `@RoutingKey("sku")` on the payload class, or `@RoutingKey("item/sku")` |
| A key from a field of a nested object | `@RoutingKey("details/sku")` on the payload class |
| A key from the metadata | `@RoutingKey("warehouse")` on the class, with that key in the metadata of the message |
| Commands and events of a Model | Nothing; the Model ID is the key |
| A command of a Model routed by something else | `@RoutingKey` on that field; it wins for the command and its event |

## Edge cases

- **A command with `@Apply` methods for several Models** has no Model ID as key: the command and its event land on
  any thread. Give it a `@RoutingKey` when the order matters.
- **Not inside a nested object.** Unlike `@ProtectData`, `@RoutingKey` on a field of an object inside the payload is
  not found. Name the path on the payload class instead.
- **One thread, several keys.** A thread handles all the keys that land on it, so a slow message also holds up
  the other keys on that thread.
- **The value counts as text.** The key is the `toString()` of the value, also when the field holds an object. Two
  values with the same text are the same key.
- **In a test.** `TestFixture.create` handles everything in the thread of the test, so the order there says
  nothing about threads. Test order across threads with `TestFixture.createAsync`.
- **A property name on the class is looked up in the metadata first,** and then in the payload.

## Do not

| Do not | Use instead |
| --- | --- |
| Put `@RoutingKey` on the Model ID of a command or event | Nothing; the Model ID is the key already |
| Give a consumer one thread only to keep messages in order | A routing key, so the consumer can use more threads |
| Keep track of order yourself in a handler | A routing key |

## Types

```java
import io.fluxzero.sdk.publishing.routing.RoutingKey;
import io.fluxzero.sdk.tracking.Consumer;
import io.fluxzero.sdk.tracking.handling.HandleEvent;
```

## More

How the work is divided over threads, and `@RoutingKey` on a handler method, are in `/docs/sdk/deep-dives/consumers`;
consumers are in `/docs/sdk/manuals/consumers`.
