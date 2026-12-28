# Replaying and moving handlers

`io.fluxzero.sdk.tracking.Consumer`, `io.fluxzero.sdk.tracking.ConsumerConfiguration`

## Purpose

A handler can be in two consumers for a while: to handle old messages again, or to move to another consumer. This
article has what to consider for that. The steps are in `/docs/sdk/guides/replay-while-live` and
`/docs/sdk/guides/move-handler-between-consumers`; most changes only need a new consumer name, as in
`/docs/sdk/manuals/consumers`.

| Need | Use |
| --- | --- |
| Handle old messages again, new ones wait | A new consumer name and `minIndex = 0` |
| Handle old messages again, new ones go on | A second consumer with `exclusive = false` and `maxIndexExclusive` |
| The same for a class with its own `@Consumer` | A subclass with the second consumer |
| Move a handler to its own consumer at a fixed moment | `minIndex` and `exclusiveBeforeMinIndex = false` |
| Move a handler back to the shared consumer | `maxIndexExclusive` and `exclusiveAfterMaxIndex = false` |

## Consumer of a handler

A handler class has the first of these that exists: the `@Consumer` on the class, the `@Consumer` on its package or a
package above it, a consumer of the builder whose filter matches it, the default consumer of its package. A `@Consumer`
on the class normally takes the handler out of the others. With `exclusive = false` the handler is in both.

## Handlers that can be replayed

During a replay next to live handling, the messages up to the end of the replay are handled twice, and the two consumers
run at the same time.

| The handler | Replay |
| --- | --- |
| Stores a document under an ID, from one message | Safe |
| Overwrites a document with values from different messages | An old value can replace a newer one. Use a new consumer name with `minIndex = 0`, so that one consumer handles everything in order |
| Sends mail, calls another system or sends a command | The effect happens again. Add a check in the handler, or do not replay it |

Without `maxIndexExclusive` the handler gets every new message twice for as long as the second consumer exists.

## Replay of a class with its own consumer

An annotation on the class would replace the `@Consumer` that is there: the handler leaves that consumer, and new
messages go to another one. Leave the class as it is and put the replay on a subclass:

```java
@Consumer(name = "customer-index")
public class CustomerIndex {
    @HandleEvent
    void handle(RegisterCustomer event) {
        ...
    }

    @Consumer(name = "customer-index-replay", minIndex = 0, maxIndexExclusive = Replay.UNTIL)
    public static class Replay extends CustomerIndex {
        /** 2027-01-15T08:00:00Z in milliseconds since 1970, as an index. */
        static final long UNTIL = 1_800_000_000_000L << 16;
    }
}
```

Register the subclass like any other handler. Remove it when the replay is done.

## Move at a fixed moment

With `minIndex` and `exclusiveBeforeMinIndex = false` the handler is in two consumers. For every message Fluxzero looks
at its index: before `minIndex` the old consumer gives it to the handler, from `minIndex` the new one does. No message
is handled twice and none is skipped. Do not add the handler to the old consumer by hand, and do not make a second
class.

- **Without `exclusiveBeforeMinIndex = false`** the new consumer owns the handler for the whole log. The messages before
  the index that were not handled yet are never handled.
- **Old code that still runs after the moment** does not know the index. It goes on in the old consumer, so messages are
  handled twice; after a move back they can be missed. So the moment must lie after the rollout.

## Move back to the shared consumer

`OrderIndex` has `@Consumer(name = "order-index")` and must go back to the consumer of its package:

```java
@Consumer(name = "order-index", maxIndexExclusive = OrderIndex.CUTOVER, exclusiveAfterMaxIndex = false)
public class OrderIndex {
    /** 2027-01-15T08:00:00Z in milliseconds since 1970, as an index. */
    static final long CUTOVER = 1_800_000_000_000L << 16;

    @HandleEvent
    void handle(PlaceOrder event) {
        ...
    }
}
```

Up to the index `order-index` handles the messages, from the index the consumer that the class has without the
annotation. Without `exclusiveAfterMaxIndex = false` the messages from the index are not handled at all. Afterwards
remove the annotation and the constant.

## Consumers configured on the builder

`ConsumerConfiguration` has the same settings. The filter of the old consumer must still match the handler, and the
consumer with the index comes first; in the other order nothing moves:

```java
@Bean
FluxzeroCustomizer consumers() {
    return builder -> builder
            .addConsumerConfiguration(ConsumerConfiguration.builder()
                    .name("customer-index")
                    .handlerFilter(handler -> handler instanceof CustomerIndex)
                    .minIndex(CustomerIndex.CUTOVER)
                    .exclusiveBeforeMinIndex(false)
                    .build(), MessageType.EVENT)
            .addConsumerConfiguration(ConsumerConfiguration.builder()
                    .name("orders")
                    .handlerFilter(handler -> handler instanceof OrderIndex || handler instanceof CustomerIndex)
                    .build(), MessageType.EVENT);
}
```

A `@Consumer` on the class can also be combined with a consumer of the builder. The filter must match the handler; the
order then does not count.

## Edge cases

- **The index.** It is the time of a message in milliseconds, shifted 16 bits. `IndexUtils.indexFromTimestamp(instant)`
  gives the same number. An annotation needs a constant, so write the number down.
- **In a test.** Use `TestFixture.createAsync()`. The log starts empty there, so a test does not show the position that
  a consumer of a running application already has. `Tracker.current()` in a handler tells which consumer handles it.

## More

The Javadoc of `Consumer` and `ConsumerConfiguration` lists every setting. Other settings of a consumer are in
`/docs/sdk/deep-dives/consumers`.
