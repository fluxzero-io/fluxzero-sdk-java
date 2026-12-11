# Send messages

`io.fluxzero.sdk.Fluxzero`

## Purpose

Code that needs something from another part of the application sends a message: a command to have something
done, a query to get an answer, an event to tell what happened. The sender does not know who handles the message
or where: in the same instance, in another instance or in another application. This keeps the parts of an
application apart and lets Fluxzero log every message.

## Send from a handler

```java
public class Checkout {
    @HandleCommand
    void handle(StartCheckout command) {
        Fluxzero.sendCommandAndWait(new ReserveStock(command.sku()));
        Integer price = Fluxzero.queryAndWait(new GetPrice(command.sku()));
        Fluxzero.publishEvent(new CheckoutStarted(command.sku(), price));
    }
}
```

| Need | Use |
| --- | --- |
| Have something done and continue when it is done | `Fluxzero.sendCommandAndWait(command)` |
| Get an answer | `Fluxzero.queryAndWait(query)` |
| Tell what happened, when it is not a change of a Model | `Fluxzero.publishEvent(event)` |
| Have something done without waiting for it | `Fluxzero.sendAndForgetCommand(command)` |

The type of the result comes from `Request<R>` on the payload: `GetPrice implements Request<Integer>` gives an
`Integer`. A command that only has `@Apply` gives no result; a handler class with a `@HandleCommand` for it can
give one.

A command that changes a Model publishes its own event; see `/docs/sdk/manuals/apply`. `publishEvent` is for a
fact that no Model owns.

## When the other side fails

| What happens at the other side | What the sender gets |
| --- | --- |
| A rule refuses, or the payload is not valid | The same functional error, thrown by `sendCommandAndWait` or `queryAndWait` |
| A technical error, mostly a runtime exception that nobody expected | A technical error; the details stay in the log |
| A command sent with `sendAndForgetCommand` fails | Nothing; the failure is logged and an `@HandleError` method can react |
| Nobody handles a message that the sender waits for | A timeout after one minute |

A handler that does not catch the error fails with it, so a functional error travels on to the first sender. See
`/docs/sdk/manuals/errors`.

## Options

- **Without blocking.** `Fluxzero.sendCommand(command)` and `Fluxzero.query(query)` give a `CompletableFuture`.
  Return it from the handler when the result comes later. The handler class then goes on with its next messages
  before the future is done; `@Consumer(awaitAsyncResults = true)` on the class makes it wait.
- **Several at once.** `sendCommands(a, b)`, `sendAndForgetCommands(a, b)`, `publishEvents(a, b)`.
- **Metadata.** Information about the message that is not part of what it says, such as the channel it came in
  on: `Fluxzero.queryAndWait(query, Metadata.of("channel", "web"))`. The handler takes a `Metadata` parameter.
- **Another waiting time.** `@Timeout(value = 5, timeUnit = TimeUnit.SECONDS)` on the payload, so that every
  sender waits the same.

## Edge cases

- **The sender of what a handler sends.** A command or query that a handler sends has the system user as its
  sender, not the user of the message that the handler is handling: a handler mostly acts for the application.
  An event that the handler publishes keeps that user, and what a web endpoint sends has the user of the request.
  To send as a user, give the user with the message:
  `Fluxzero.queryAndWait(new Message(query).addUser(sender))`.
- **Waiting for a request that the same consumer handles.** A consumer handles its messages one after the
  other, and handler classes share a consumer unless `@Consumer` gives them their own. A method that waits for a
  command or query which its own consumer must handle waits for itself and gets a timeout. Give the other handler
  its own consumer, or let the payload handle itself: a self-handling payload runs where it is sent. A test with
  `TestFixture.create` fails on this with a message that names both handlers.
- **Wait or forget.** Waiting makes the sender fail when the command fails. Use `sendAndForgetCommand` when the
  sender must go on whatever happens, such as for a notification.
- **A forgotten command is not lost.** `sendAndForgetCommand` and `publishEvent` do not wait in the method, but a
  handler only counts its messages as done when what it sent is stored. So a handler need not wait to be sure
  that the message is sent.
- **In a test.** `expectCommands(...)` and `expectEvents(...)` see everything that was sent while the `when` ran,
  also the messages that a handler sent.

## Do not

| Do not | Use instead |
| --- | --- |
| Call a method of another handler class, or inject it | Send a command or query |
| Publish an event for a change of a Model | `@Apply` in the command; its payload is the event |
| Send a query to check a rule | A Model parameter in `@AssertLegal` |
| Send messages in `@Apply` | A handler of the event; see `/docs/sdk/manuals/handlers` |
| Raise the timeout because a request gets no answer | Find out why nobody handles it |
| Use `sendAndForgetCommand` to make the sender faster when the result matters | `sendCommandAndWait` |

## Types

```java
import io.fluxzero.common.api.Metadata;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.common.Message;
import io.fluxzero.sdk.publishing.Timeout;
import io.fluxzero.sdk.tracking.handling.HandleCommand;
import io.fluxzero.sdk.tracking.handling.Request;
```

## More

Timeouts and what a handler does with a request that came too late are in `/docs/sdk/messages/request-timeouts`.
A payload that only this application may handle is in `/docs/sdk/messages/local-only`, and a message log of your
own in `/docs/sdk/messages/custom-topics`.
