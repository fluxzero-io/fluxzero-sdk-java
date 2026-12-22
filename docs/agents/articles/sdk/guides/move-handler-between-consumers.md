# Move a handler to another consumer

This guide shows how to move a handler from one consumer to another without missing a message. Use it when:

- one handler of a shared consumer needs a consumer of its own, for example because it is slow;
- the handlers of two consumers must share one consumer again.

**Most moves do not need this guide.** A consumer remembers how far it is in the log. A handler that simply
gets another `@Consumer` name starts in the new consumer at the end of the log, and only misses the messages that
its old consumer had not handled yet at that moment. For most handlers that is nothing, or a few messages that do
not matter. Follow this guide only for a busy production application and a handler for which a missed message is
a real problem. Otherwise change the name and be done; see `/docs/sdk/manuals/consumers`.

The move is done at a fixed index: the old consumer handles everything before it, the new consumer everything
from it. The example has two handlers of events, `OrderIndex` and `CustomerIndex`.

## 1. Choose the index

```java
public class Cutover {
    /** 2027-01-15T08:00:00Z in milliseconds since 1970, as an index. */
    public static final long INDEX = 1_800_000_000_000L << 16;
}
```

An index is the time of a message in milliseconds, shifted 16 bits; `IndexUtils.indexFromTimestamp(instant)`
gives the same number. An annotation needs a constant, so write the number down. Take a moment after the
release is fully rolled out.

## 2. Split: give one handler a consumer of its own

`OrderIndex` and `CustomerIndex` share a consumer, for example the one of their package. `CustomerIndex` moves to
`customer-index`:

```java
@Consumer(name = "customer-index", minIndex = Cutover.INDEX, exclusiveBeforeMinIndex = false)
public class CustomerIndex {
    @HandleEvent
    void handle(RegisterCustomer event) {
        ...
    }
}
```

- `CustomerIndex` gets the events before the index in the consumer it had, and the events from the index in
  `customer-index`. `OrderIndex` does not change.
- **`exclusiveBeforeMinIndex = false` is needed.** Without it the new consumer owns the handler for the whole
  log, and the events before the index that were not handled yet are never handled.
- `customer-index` is a name that was not used before.

## 3. Merge: bring a handler back into the shared consumer

`OrderIndex` runs in `order-index` and must go back to the consumer of its package:

```java
@Consumer(name = "order-index", maxIndexExclusive = Cutover.INDEX, exclusiveAfterMaxIndex = false)
public class OrderIndex {
    @HandleEvent
    void handle(PlaceOrder event) {
        ...
    }
}
```

- `order-index` goes on from its own position up to the index. From the index the handler is in the consumer
  it would have without the annotation.
- **`exclusiveAfterMaxIndex = false` is needed.** Without it the events from the index are not handled at all.
- Do the same for every handler that moves.

## 4. Roll out, and clean up later

1. Deploy as usual; no downtime is needed. Before the moment of the index, old and new instances do the same:
   the old consumer handles the handler.
2. Every instance with the old code must be gone before the moment of the index. An old instance that still runs
   after it handles the handler in the old consumer too, so some messages are handled twice. If that may happen,
   choose a later moment.
3. When the old consumer has handled everything before the index, clean up. After a split, remove `minIndex` and
   `exclusiveBeforeMinIndex`. After a merge, remove the `@Consumer` annotation.

## A consumer that is set on the builder

The same settings exist on `ConsumerConfiguration`, for an application that sets its consumers on the builder
instead of with `@Consumer`. There the order counts: the consumer with the index comes before the one that keeps
the handler.

```java
@Bean
FluxzeroCustomizer consumers() {
    return builder -> builder
            .addConsumerConfiguration(ConsumerConfiguration.builder()
                    .name("customer-index")
                    .handlerFilter(handler -> handler instanceof CustomerIndex)
                    .minIndex(Cutover.INDEX)
                    .exclusiveBeforeMinIndex(false)
                    .build(), MessageType.EVENT)
            .addConsumerConfiguration(ConsumerConfiguration.builder()
                    .name("orders")
                    .handlerFilter(handler -> handler instanceof OrderIndex || handler instanceof CustomerIndex)
                    .build(), MessageType.EVENT);
}
```

With `orders` first, `orders` keeps the handler and nothing moves.

## Test it

Use the asynchronous fixture; the synchronous one gives each message to its handlers directly and reads nothing
again. An index follows the time of the fixture:

```java
TestFixture fixture = TestFixture.createAsync(new OrderIndex(), new CustomerIndex())
        .atFixedTime(Instant.parse("2027-01-15T07:59:00Z"));

fixture.givenEvents(beforeTheIndex)
        .givenElapsedTime(Duration.ofMinutes(2))
        .whenEvent(afterTheIndex)
        .expectCommands(...);
```

Both events must have their effect. To see which consumer handled a message, read `Tracker.current()` in the
handler.

## See also

- `/docs/sdk/manuals/consumers`: consumers in general.
- `/docs/sdk/guides/replay-while-live`: handle the past again while new messages go on.
- The Javadoc of `Consumer` and `ConsumerConfiguration`: every setting.
