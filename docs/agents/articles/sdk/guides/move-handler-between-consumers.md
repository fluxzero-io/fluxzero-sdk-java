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
from it. Only the handler class that moves changes. The example has two handlers of events, `OrderIndex` and
`CustomerIndex`.

## 1. Split: give one handler a consumer of its own

`OrderIndex` and `CustomerIndex` have no `@Consumer`, so they share the consumer of their package:

```java
public class CustomerIndex {
    @HandleEvent
    void handle(RegisterCustomer event) {
        ...
    }
}
```

`CustomerIndex` moves to `customer-index`. Add the index and the annotation to the class:

```java
@Consumer(name = "customer-index", minIndex = CustomerIndex.CUTOVER, exclusiveBeforeMinIndex = false)
public class CustomerIndex {
    /** 2027-01-15T08:00:00Z in milliseconds since 1970, as an index. */
    public static final long CUTOVER = 1_800_000_000_000L << 16;

    @HandleEvent
    void handle(RegisterCustomer event) {
        ...
    }
}
```

- **The index** is the time of a message in milliseconds, shifted 16 bits;
  `IndexUtils.indexFromTimestamp(instant)` gives the same number. An annotation needs a constant, so write the
  number down. Take a moment after the release is fully rolled out.
- **Nothing else changes.** `CustomerIndex` is now in two consumers: the one of its package and
  `customer-index`. For every event Fluxzero looks at its index: before the index the package consumer gives it
  to the handler, from the index `customer-index` does. No event is handled twice and none is skipped.
- The package consumer goes on from the position it had. `OrderIndex` stays in it for all events.
- **`exclusiveBeforeMinIndex = false` is needed.** Without it the new consumer owns the handler for the whole
  log, and the events before the index that were not handled yet are never handled.
- `customer-index` is a name that was not used before.

## 2. Merge: bring a handler back into the shared consumer

`OrderIndex` has `@Consumer(name = "order-index")` and must go back to the consumer of its package. Add the index
to the annotation it has:

```java
@Consumer(name = "order-index", maxIndexExclusive = OrderIndex.CUTOVER, exclusiveAfterMaxIndex = false)
public class OrderIndex {
    /** 2027-01-15T08:00:00Z in milliseconds since 1970, as an index. */
    public static final long CUTOVER = 1_800_000_000_000L << 16;

    @HandleEvent
    void handle(PlaceOrder event) {
        ...
    }
}
```

- `order-index` goes on from its own position up to the index. From the index the handler is in the consumer
  it would have without the annotation, here the one of its package.
- **`exclusiveAfterMaxIndex = false` is needed.** Without it the events from the index are not handled at all.
- Do the same for every handler that moves.

## 3. Roll out, and clean up later

1. Deploy as usual; no downtime is needed. Before the moment of the index, old and new instances do the same:
   the old consumer handles the handler.
2. Every instance with the old code must be gone before the moment of the index. Old code does not know the
   index. After a split it goes on in the old consumer, and the new consumer handles the same events again.
   After a merge an event from the index can be missed. If old code may still run then, choose a later moment.
3. When the old consumer has handled everything before the index, clean up. After a split, remove `minIndex`,
   `exclusiveBeforeMinIndex` and the constant; `@Consumer(name = "customer-index")` stays. After a merge, remove
   the `@Consumer` annotation and the constant.

## A consumer that is set on the builder

The same settings exist on `ConsumerConfiguration`, for an application that sets its consumers on the builder
instead of with `@Consumer`. Two things are different there:

- The handler must be in both consumers: the filter of the old consumer still matches it.
- The order counts: the consumer with the index comes before the one that keeps the handler.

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

With `orders` first, `orders` keeps the handler and nothing moves. A handler with the `@Consumer` of step 1 may
also be in a consumer of the builder; the filter of that consumer must match it, and the order does not count.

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

Both events must have their effect, each one time. To see which consumer handled a message, read
`Tracker.current()` in the handler.

## Keep in mind

- **One annotation is the whole move.** Do not add the handler to the old consumer by hand, and do not make a
  second handler class; the handler is still in its old consumer.
- **The two `exclusive...` settings are not optional.** Without them events are lost, as steps 1 and 2 say.
- **The moment must lie after the rollout.** See step 3.
- **In a test the log starts empty.** The test of this guide shows the two halves of the move, not the position
  that a consumer of a running application already has.

## See also

- `/docs/sdk/manuals/consumers`: consumers in general.
- `/docs/sdk/guides/replay-while-live`: handle the past again while new messages go on.
- The Javadoc of `Consumer` and `ConsumerConfiguration`: every setting.
