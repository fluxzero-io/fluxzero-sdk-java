# Handle a message where it is sent

`io.fluxzero.sdk.tracking.handling.LocalHandler`, `io.fluxzero.sdk.tracking.TrackSelf`,
`io.fluxzero.sdk.publishing.LocalOnly`

## Purpose

A message normally goes into its log first, and a consumer handles it later in a thread of its own. A message can
also be handled where it is sent: in the thread of the sender, without being stored. That is what a payload that
handles itself does, such as a query or a command that calls another system. `@TrackSelf` sends such a payload
through the log after all, `@LocalHandler` makes a handler class local, and `@LocalOnly` keeps a message inside the
application.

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
| The same, through the log | `@TrackSelf` on the payload |
| A handler class that handles where the message is sent | `@LocalHandler` on the class or the method |
| Local, and stored as well | `@LocalHandler(logMessage = true)` |
| A message that may never leave the application | `@LocalOnly` on the payload |

## Through the log

```java
@TrackSelf
public record RequestShipment(@NotNull OrderId orderId) implements Request<ShipmentId> {
    @HandleCommand
    ShipmentId handle() {
        ...
    }
}
```

With `@TrackSelf` the command is stored in the command log and a consumer handles it in its own thread. Handler
classes of the command get it too. Use it when the command must be in the log: to be seen by other handlers, to be
handled again later, or to be handled in order per routing key; see `/docs/sdk/manuals/routing-key`.

## A handler class that is local

`@LocalHandler` on a handler class lets it handle in the thread of the sender, and the message is not stored. For
a query that is answered often from what the application already holds, see `/docs/sdk/manuals/queries`. With
`@LocalHandler(logMessage = true)` the message is handled locally and stored as well, so handler classes of the
message get it too.

## A message that stays inside

```java
@LocalOnly
public record ClearPriceCache(String category) {
    @HandleCommand
    void handle() {
        ...
    }
}
```

`@LocalOnly` does not make a handler local; it stops the message from leaving the application. A command without
a local handler fails with a `LocalOnlyDispatchException`, also when it is sent with `sendAndForgetCommand`. An
event without a local handler is dropped without an error, and a handler class that is not local never gets it.
Use it only where a message outside the application would be a security risk.

## Edge cases

- **`@LocalHandler` on an event handler takes the event from the rest.** The event is handled in the thread of the
  publisher and is not stored, so handler classes that are not local do not get it. Use `logMessage = true` when
  others need the event too.
- **The synchronous fixture does not show the difference.** `TestFixture.create` runs every handler in the thread
  of the test, and there a handler class also gets a message that was handled locally. Check what reaches whom with
  `TestFixture.createAsync`, which behaves as the application does.

## Do not

| Do not | Use instead |
| --- | --- |
| Add `@TrackSelf` or `@LocalHandler` to a payload that handles itself by default | Nothing; add `@TrackSelf` when it must go through the log |
| Put `@LocalHandler` on an event handler that other handlers depend on | A normal handler class, or `logMessage = true` |
| Use `@LocalOnly` to make a handler local | A handler in the payload, or `@LocalHandler` |
| Decide between local and tracked from a test with `TestFixture.create` | A test with `TestFixture.createAsync` |

## Types

```java
import io.fluxzero.sdk.publishing.LocalOnly;
import io.fluxzero.sdk.publishing.LocalOnlyDispatchException;
import io.fluxzero.sdk.tracking.TrackSelf;
import io.fluxzero.sdk.tracking.handling.HandleCommand;
import io.fluxzero.sdk.tracking.handling.LocalHandler;
import io.fluxzero.sdk.tracking.handling.Request;
import jakarta.validation.constraints.NotNull;
```

## More

`/docs/sdk/messages/commands/self-handling` compares local and tracked commands, and `/docs/sdk/messages/local-only`
describes the boundary of `@LocalOnly`.
