# Consumers in depth

`io.fluxzero.sdk.tracking.Consumer`, `io.fluxzero.sdk.tracking.ErrorHandler`

## Purpose

This article has the less common settings of a consumer. Start with `/docs/sdk/manuals/consumers`; most handlers need
no `@Consumer` at all.

| Need | Use |
| --- | --- |
| Keep another order than the routing key of the message gives | `ignoreSegment = true` with `@RoutingKey` on the handler method |
| Handle all messages strictly one after the other | `singleTracker = true` |
| Wait for a returned future | `awaitAsyncResults = true` |
| Try again with other times or for other errors | A class that extends `RetryingErrorHandler` |
| Handle only a part of the log | `minIndex` and `maxIndexExclusive` |
| Every instance of the application gets every message | `@HandleNotification`; see `/docs/sdk/manuals/websocket` |

## Distribution over threads and instances

The messages of a log are divided over the threads of a consumer by their routing key, over all running instances
together. With `threads = 4` and two instances there are eight threads. Messages with the same key go to one thread,
in order. A thread handles many keys, so a slow message also holds up other keys on that thread.

## Message order with `ignoreSegment`

`BookingMade` has the booking as its key, but this handler must handle the bookings of one hotel in order:

```java
public record BookingMade(@RoutingKey String bookingId, String hotelId) {
}

@Consumer(name = "hotel-occupancy", threads = 4, ignoreSegment = true)
public class HotelOccupancy {
    @HandleEvent
    @RoutingKey("hotelId")
    void handle(BookingMade event) {
        ...
    }
}
```

Both settings are needed. Without `ignoreSegment = true` the `@RoutingKey` on the method does nothing, and two bookings
of one hotel can be handled at the same time. Every thread now reads all messages and handles only its own hotels, so
use this for one consumer and not as a habit.

When no key gives the right order, `singleTracker = true` lets one thread do everything, also with more instances.

## Handlers that return a `CompletableFuture`

```java
@Consumer(name = "carrier-labels", awaitAsyncResults = true)
public class CarrierLabels {
    @HandleEvent
    CompletableFuture<?> handle(ShipOrder event) {
        return Fluxzero.sendWebRequest(WebRequest.post("https://carrier.example/labels")
                .payload(new CarrierLabel(event.orderId())).build());
    }
}
```

By default a consumer does not wait for a returned future. After a crash the work of that future can be lost, because
the consumer already counted the message as done. With `awaitAsyncResults = true` the consumer waits before it counts
a batch of messages as done. Within a batch the next message still starts before the previous future is done. When
each message must be finished before the next one starts, do not return the future but wait for it in the method.

What a handler stores or sends itself needs no setting: the consumer waits until that is stored.

## Custom error handlers

`RetryingErrorHandler` and `ForeverRetryingErrorHandler` have constructors for other choices. `errorHandler` takes a
class, so extend one and give the choices in a constructor without parameters:

```java
public class PspErrorHandler extends RetryingErrorHandler {
    public PspErrorHandler() {
        super(10, Duration.ofSeconds(5), error -> !(error instanceof FunctionalException), false, true);
    }
}

@Consumer(name = "psp-refunds", errorHandler = PspErrorHandler.class)
public class PspRefunds {
    ...
}
```

The parameters are the number of retries, the time between them, the errors that are tried again, whether the consumer
stops when it does not succeed, and whether functional errors are logged. The first retry is immediate.

- **While a message is tried again, the thread handles nothing else.** Keep the total time short, or give the handler
  its own consumer.
- **Every retry runs the whole method again.** What the method did before the error happens again; see
  `/docs/sdk/deep-dives/handlers`.
- **Stopping also applies to errors that are not tried again.** With `true` as the fourth parameter, a functional error
  stops the thread at once. `ThrowingErrorHandler` does the same for every error. Handling goes on after a restart of
  the application, with the same message first.

## Limit a consumer to an index range

```java
@Consumer(name = "refund-correction", minIndex = RefundCorrection.FROM, maxIndexExclusive = RefundCorrection.UNTIL)
public class RefundCorrection {
    /** 2027-01-15 08:00 and 08:10 UTC in milliseconds since 1970, as an index. */
    public static final long FROM = 1_800_000_000_000L << 16;
    public static final long UNTIL = 1_800_000_600_000L << 16;

    @HandleEvent
    void handle(RequestRefund event) {
        ...
    }
}
```

The consumer handles the messages from `FROM` up to, but not including, `UNTIL`. An index is the time of the message in
milliseconds, shifted 16 bits; `IndexUtils.indexFromTimestamp(instant)` gives the same number. An annotation needs a
constant, so write the number down.

## Edge cases

- **A type filter.** `typeFilter = ".*Shipped"` is a regular expression on the full type name. It is seldom needed:
  Fluxzero already leaves out the messages that no handler of the consumer can handle.
- **Handlers without `@Consumer`** share a consumer per package. With the property
  `fluxzero.tracking.unconfiguredHandlerConsumerMode=perHandler` every handler class gets its own. Applications with a
  `fluxzero.defaults.version` from before 2026-07-27 group them in another way.
- **In a test.** Threads, ranges, type filters and error handlers only count with `TestFixture.createAsync()`. With
  `TestFixture.create()` the handlers are called directly, once. A new consumer in a test starts at the beginning of
  the log of that test, also without `minIndex`.

## Do not

| Do not | Instead |
| --- | --- |
| Use `singleTracker` or one thread to keep messages about one thing in order | A routing key; see `/docs/sdk/manuals/routing-key` |
| Catch errors in the handler and try again there | An error handler on the consumer |
| Use `ForeverRetryingErrorHandler` for work that can keep failing for one message | `RetryingErrorHandler`, and repair the message later; see `/docs/sdk/guides/repair-failed-messages` |

## More

The Javadoc of `Consumer` lists every setting, that of `ErrorHandler` the contract of an error handler. Moving a
handler is in `/docs/sdk/guides/move-handler-between-consumers`, handling the past again next to new messages in
`/docs/sdk/guides/replay-while-live`.
