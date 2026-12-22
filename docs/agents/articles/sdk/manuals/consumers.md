# Give handlers their own consumer

`io.fluxzero.sdk.tracking.Consumer`

## Purpose

A consumer reads a message log and remembers how far it is. Handlers get their messages through a consumer, and
Fluxzero gives every handler class one without any code. `@Consumer` is for a handler class that needs something
of its own: its own pace, more threads, another reaction to a failure, or a start at the beginning of the log.

## A consumer of its own

```java
@Consumer(name = "shipping-mails", threads = 2)
public class ShippingMails {
    @HandleEvent
    void handle(OrderShipped event) {
        Fluxzero.sendCommandAndWait(new SendShippingMail(event.orderId()));
    }
}
```

The name is what Fluxzero remembers the position under. Every running instance of the application with this
consumer shares the work, and a restart continues where the consumer was. Without `@Consumer`, the handler
classes of one package share a consumer per kind of message.

| Need | Use |
| --- | --- |
| Slow work that must not hold up other handlers | An own consumer for the class |
| More work at the same time | `threads = 4`; equal routing keys retain their ordering |
| The same consumer for a whole package | `@Consumer` in `package-info.java` |
| Try again when a handler fails | `errorHandler = RetryingErrorHandler.class` |
| Handle messages that are already in the log | A new name and `minIndex = 0` |
| Only some types of the log | `typeFilter = ".*Shipped"`, a regular expression on the type name |

A type filter is seldom needed: Fluxzero already leaves out the messages that no handler of the consumer can
handle.

## Handle the past again

```java
@Consumer(name = "order-statistics-v2", minIndex = 0)
public class OrderStatistics {
    @HandleEvent
    void handle(PlaceOrder event) {
        ...
    }
}
```

A consumer with a new name starts at the end of the log and only gets what comes after. `minIndex = 0` lets it
start at the beginning of the retained log. This is how a new view is filled, and
how a changed handler is run again: give it a new name. `maxIndexExclusive` ends the range;
`IndexUtils.indexFromTimestamp(instant)` gives the index of a moment.

## When a handler fails

| `errorHandler` | What it does |
| --- | --- |
| `LoggingErrorHandler` (the standard) | Logs the failure and goes on with the next message |
| `RetryingErrorHandler` | Tries a technical error up to five times, then goes on; a functional error is not tried again |
| `ForeverRetryingErrorHandler` | Keeps trying a technical error; nothing else of this consumer is handled meanwhile |
| `ThrowingErrorHandler` | Stops the tracker that got the error until the application restarts; other instances go on |

The standard is right for most handlers: a failure is logged, an `@HandleError` method can react, and the work
can be repaired later; see `/docs/sdk/manuals/errors`.

## Edge cases

- **Waiting for a request that the same consumer handles.** A consumer with one thread handles one message at a
  time. A handler that sends a command or query and waits for a handler of its own consumer waits for itself.
  Give one of the two an own consumer; see `/docs/sdk/manuals/sending`.
- **A new name forgets the position.** Renaming a consumer makes a new one, which starts at the end of the log
  and misses what was not handled under the old name.
- **Handling the past again repeats the effects.** A handler that sends mail or calls another party does that
  again for old messages. A mutable view also needs a safe writer: an old write can overwrite newer state.
  See `/docs/sdk/guides/replay-while-live` for when two consumers are suitable; external effects must be safe to repeat.
- **Order with more threads.** Messages with the same routing key, such as the commands and events of one Model,
  are handled in order. Messages about different things are not.
- **A returned future.** The consumer goes on with the next messages before the future is done.
  `awaitAsyncResults = true` makes it wait.
- **In a test.** The asynchronous fixture runs every consumer, and a consumer that is registered later reads the
  test's log from the beginning, with or without `minIndex`. The synchronous fixture gives each message to its
  handlers directly: a handler that is registered later gets nothing of what came before.

## Do not

| Do not | Use instead |
| --- | --- |
| Give every handler class a `@Consumer` | Nothing; a handler has a consumer already |
| Keep a position or a "last handled" marker yourself | The consumer keeps it |
| Put `@Consumer` on a payload | On the handler class, or on the package, such as for a group of commands with `@Apply` |
| Use `ThrowingErrorHandler` to try again | `RetryingErrorHandler`; throwing stops the consumer |
| Change the name of a consumer to tidy up | Keep the name; a new name is a new consumer |
| Start threads or a queue of your own in a handler | `threads` on the consumer |

## Types

```java
import io.fluxzero.sdk.tracking.Consumer;
import io.fluxzero.sdk.tracking.ForeverRetryingErrorHandler;
import io.fluxzero.sdk.tracking.IndexUtils;
import io.fluxzero.sdk.tracking.RetryingErrorHandler;
import io.fluxzero.sdk.tracking.handling.HandleEvent;
```

## More

Moving a handler to another consumer without missing a message is in
`/docs/sdk/guides/move-handler-between-consumers`, and handling the past again while new messages go on in
`/docs/sdk/guides/replay-while-live`. All settings of a consumer are in the Javadoc of `Consumer`.
`/docs/sdk/tracking` describes tracking as a whole and `/docs/sdk/tracking/error-policy` the choice of what
happens after a failure.
