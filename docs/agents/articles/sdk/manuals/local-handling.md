# Handle a message where it is sent

`io.fluxzero.sdk.tracking.handling.LocalHandler`

## Purpose

A message normally goes into its log first, and a consumer handles it later in a thread of its own. A message can
also be handled where it is sent: in the thread of the sender, without being stored. That is what a payload that
handles itself does, such as a query or a command that calls another system. `@LocalHandler` makes other handlers
local and sets how local handling behaves.

## A payload that handles itself

```java
public record RequestShipment(@NotNull OrderId orderId) implements Request<ShipmentId> {
    @HandleCommand
    ShipmentId handle() {
        ...   // call the carrier and return its shipment ID
    }
}
```

The command is handled in the thread of the sender, which gets the result straight away. It is not stored, and a
handler class with a `@HandleCommand` method for `RequestShipment` does not get it. The call to the carrier is in
`/docs/sdk/web/outbound-requests`.

| Need | Use |
| --- | --- |
| Handle where the message is sent | A handler method in the payload; that is local without an annotation |
| A handler class that handles where the message is sent | `@LocalHandler` on the class, the method or the package |
| Local, and stored as well | `@LocalHandler(logMessage = true)` |
| Measure how long local handling takes | `@LocalHandler(logMetrics = true)` |
| Work at a later moment, handled locally | A schedule that handles itself |

## A handler class that is local

`@LocalHandler` on a handler class lets it handle in the thread of the sender, and the message is not stored. On a
package it applies to every handler class in it, and on a method only to that method. For a query that is answered
often from what the application already holds, see `/docs/sdk/manuals/queries`.

## Settings for local handling

```java
@LocalHandler(logMessage = true)
public record RequestShipment(@NotNull OrderId orderId) implements Request<ShipmentId> {
    @HandleCommand
    ShipmentId handle() {
        ...
    }
}
```

`@LocalHandler` on a payload that handles itself changes nothing about where it is handled, but gives it the
settings. With `logMessage = true` the command is handled locally and stored as well, so handler classes of the
command get it too. With `logMetrics = true` every handling publishes a `HandleMessageEvent` metric with its
duration; local handling publishes no metrics otherwise.

## A schedule that handles itself

```java
public record ExpireQuote(@NotNull QuoteId quoteId) {
    @HandleSchedule
    void handle() {
        ...
    }
}

Fluxzero.schedule(new ExpireQuote(quoteId), "expire-" + quoteId, Duration.ofDays(1));
```

When the time has come, the application handles the schedule itself instead of a consumer, and a handler class with
a `@HandleSchedule` method for `ExpireQuote` does not get it. Delayed work that follows from a Model is a
`@Deadline` on that Model; see `/docs/sdk/manuals/scheduling`.

## Options

- **Through the log after all.** `@TrackSelf` on a payload that handles itself stores it, and a consumer handles it
  in its own thread. Handler classes of the message get it too. Use it when the message must be seen by other
  handlers, handled again later or handled in order per routing key; see `/docs/sdk/manuals/routing-key`.
- **Never outside the application.** `@LocalOnly` on a payload does not make a handler local; it stops the message
  from leaving the application. A command without a local handler fails with a `LocalOnlyDispatchException`, and an
  event without one is dropped without an error. Use it only where a message outside the application would be a
  security risk.

## Edge cases

- **`@LocalHandler` on an event handler keeps the event local.** Every local handler of the event gets it, in the
  thread of the publisher. It is not stored, so handler classes that are not local do not get it. Use
  `logMessage = true` when they need it too; the event is then stored once, also with several such handlers.
- **A command is handled locally or by a consumer, not both.** A handler class with a passive `@HandleCommand` gets a
  locally handled command only when it is stored with `logMessage = true`.
- **`@Periodic` on a payload that handles itself starts by itself.** A Spring application finds the class in its
  component scan and starts the schedule, which then runs in the application. In a test, pass the class to the
  fixture: `TestFixture.create(RefreshRates.class)`. Set `fluxzero.scheduling.autoStartSelfHandling=false` to
  start it by hand.

## Do not

| Do not | Use instead |
| --- | --- |
| Add `@TrackSelf` or `@LocalHandler` to a payload that handles itself by default | Nothing; add them only for the log or for a setting |
| Put `@LocalHandler` on an event handler that other handlers depend on | A normal handler class, or `logMessage = true` |
| Use `@LocalOnly` to make a handler local | A handler in the payload, or `@LocalHandler` |

## Types

```java
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.publishing.LocalOnly;
import io.fluxzero.sdk.publishing.LocalOnlyDispatchException;
import io.fluxzero.sdk.scheduling.Periodic;
import io.fluxzero.sdk.tracking.TrackSelf;
import io.fluxzero.sdk.tracking.handling.HandleCommand;
import io.fluxzero.sdk.tracking.handling.HandleSchedule;
import io.fluxzero.sdk.tracking.handling.LocalHandler;
import io.fluxzero.sdk.tracking.handling.Request;
import io.fluxzero.sdk.tracking.metrics.HandleMessageEvent;
import jakarta.validation.constraints.NotNull;
import java.time.Duration;
```

## More

`/docs/sdk/messages/commands/self-handling` compares local and tracked commands, and `/docs/sdk/messages/local-only`
describes the boundary of `@LocalOnly`.
