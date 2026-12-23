# Handlers

`io.fluxzero.sdk.tracking.handling.HandleCommand`, `io.fluxzero.sdk.tracking.handling.HandleEvent`

## Purpose

A handler is a method that receives a message and does something with it. Most work needs none: a command that
changes a Model has `@Apply`, and a query answers itself. A handler class is for what remains. The two that come
back most are doing something after a fact (`@HandleEvent`) and a command that does something other than changing
a Model (`@HandleCommand`). The others, such as the endpoints of a web API (`@HandleGet`, `@HandlePost`), follow
the same pattern and are named under "More".

A handler class is a plain class with handler methods; in a Spring application it has `@Component`, which is all
that is needed to register it. It holds no data between messages; a handler that has to remember something is a
`@Stateful` handler.

## React after something happened

```java
public class OrderNotifier {
    @HandleEvent
    void handle(MarkOrderPaid event, Order order) {
        Fluxzero.sendAndForgetCommand(new NotifyCustomer(order.customerId(), "Your order is paid"));
    }
}
```

When a command changes a Model, its payload is published as the event. The event is what was asked and done,
`MarkOrderPaid`, and not a second type that describes the new state, such as `OrderStatusChanged`. So the handler
takes the type of the command. It is only called when the command changed a Model. The `Order` parameter is the
order after that change, found by the ID in the event; a `Graph<Order>` parameter also gives the order before it.

A reaction that changes a Model sends a command, as here. That keeps one way in for every change.

| Need | Use |
| --- | --- |
| One kind of event | A parameter of that type |
| Several kinds of events | A parameter of an interface or superclass they share, such as `handle(OrderEvent event)` |
| Every change of a Model and the Models below it | A `Graph<T>` as the only parameter; see `/docs/sdk/manuals/graph` |
| A fact that is not a change of a Model | Publish it with `Fluxzero.publishEvent(new PaymentReceived(orderId))` and handle that type |
| The Model, the sender, the time | Parameters; see `/docs/sdk/manuals/parameters` |

Every handler class that has a method for an event gets that event; the classes do not know of each other.
Within one class only the most specific method is called: with a method for `OrderEvent` and one for
`MarkOrderPaid`, a `MarkOrderPaid` goes to the second only.

## A command that does not change a Model

```java
public record SendReceipt(@NotNull OrderId orderId, @NotBlank @Email String email) implements Request<String> {
}

public class Receipts {
    @HandleCommand
    String handle(SendReceipt command, @Nullable Order order) {
        if (order == null) {
            throw OrderErrors.notFound;
        }
        if (order.status() != OrderStatus.PAID) {
            throw OrderErrors.noReceipt;
        }
        return Fluxzero.sendCommandAndWait(new SendEmail(command.email(), "Your receipt", receiptOf(order)));
    }
}
```

What leaves the application, here the email, is a command of its own. That command carries the request and handles
itself with a web request; see `/docs/sdk/manuals/web-requests`.

The sender gets what the method returns, or the error that it throws: `String receipt =
Fluxzero.sendCommandAndWait(new SendReceipt(orderId, email))`. The constraints on the command are checked before the
method runs. A command that is handled this way is not an event afterwards; only an applied command is.

The command goes through the command log to the application that has the handler, like a query to a handler
class; see `/docs/sdk/manuals/queries`.

## Where the handler lives

| The handler is | Use it when |
| --- | --- |
| An `@Apply` method in the command | The command changes a Model; see `/docs/sdk/manuals/apply` |
| A `@HandleCommand` or `@HandleQuery` method in the payload itself | The payload can do the work alone, without anything that a class has to hold |
| A method in a handler class | The work needs a client, a setting or another object, or follows an event |
| A handler class that calls `Fluxzero.assertAndApply(command)` | The command changes a Model and has to do something around it; see `/docs/sdk/manuals/apply` |

## A handler that runs a second time

A message is normally handled once. After a crash in the middle of the work, or when the past is handled again, a
handler gets the same message a second time. Do not keep a list of handled messages. Let the thing that is changed
decide:

| The handler | The second time does no harm when |
| --- | --- |
| Sends a command to a Model | The command has a rule: an `@AssertLegal` that refuses it, or an `@Apply` that returns the Model unchanged. An unchanged Model publishes no event, so nothing follows |
| Calls another party | The call carries an ID from the message, such as the payment ID, as the key by which the other party recognizes a repeat |
| Fills a view or a document | Always; writing the same document again changes nothing |
| Sends mail, or does something else that nobody can recognize | It cannot be excluded. First record the fact in a Model with a command as above and send from the event of that command; a repeat is then only possible when that one handler stops halfway |

The first row, for a handler that marks a refund as paid when the payment provider reports it:

```java
public class RefundHandler {
    @HandleEvent
    void handle(PspRefundCompleted event) {
        Fluxzero.sendCommandAndWait(new MarkRefundPaid(event.refundId()));
    }
}

public record MarkRefundPaid(RefundId refundId) {
    @Apply
    Refund apply(Refund refund) {
        return refund.paid() ? refund : refund.toBuilder().paid(true).build();
    }
}
```

The second time the refund is already paid, the Model stays as it is and no `MarkRefundPaid` event is published.
With an `@AssertLegal` that throws instead, the second command is refused; that fails the event handler, and the
failure is logged, see `/docs/sdk/manuals/errors`. Use the rule that throws when a repeat is a mistake of a caller,
and the `@Apply` that changes nothing when a repeat is normal.

The second row, for a handler that asks the payment provider for the refund:

```java
@HandleEvent
void handle(RequestRefund event) {
    Fluxzero.sendWebRequestAndWait(WebRequest.post("https://psp.example/refunds")
            .header("Idempotency-Key", event.refundId().toString())
            .payload(new PspRefund(event.amount())).build());
}
```

The key is the ID of the refund, so it is the same every time this event is handled.

## Options

| Need | Use |
| --- | --- |
| A handler class with its own position in the log, its own threads or its own error handling | `@Consumer(name = "notifications")` on the class; see `/docs/sdk/manuals/consumers` |
| A handler that is called where the message is sent, in the same thread | `@LocalHandler` on the class or method |
| A command handler whose result nobody waits for | `@HandleCommand(passive = true)` |
| A result that comes later, such as from a call that is still running | Return a `CompletableFuture`; the sender gets its value, or its error |

## Edge cases

- **Changing a Model from a handler.** A handler can apply a payload itself with
  `Fluxzero.assertAndApply(payload)` instead of sending a command; see `/docs/sdk/manuals/apply`. Sending the
  command is the standard.
- **A Model parameter in a command handler.** When the Model does not exist, the command is refused with
  `Not found`. Take the Model as `@Nullable` when the handler has something to do without it, or gives an error of
  its own as in the example.
- **A passive command handler in a test.** `whenCommand` waits for a result, and a passive handler gives none, so
  the test fails with a timeout. Send the command with `whenExecuting(fluxzero ->
  Fluxzero.sendAndForgetCommand(command))`.
- **A handler that returns a `CompletableFuture`, in a test.** `TestFixture.create()` does not wait for a future
  that is completed later by another thread: the test fails with `did not receive a dispatch result in time`. Test
  such a handler with `TestFixture.createAsync()`.
- **A handler that fails.** A failing event handler does not undo the command that led to the event; the command
  has succeeded and the event stays. What happens to the failed message is set by the error handling of the
  consumer; see `/docs/sdk/manuals/consumers`.
- **The order between handlers.** Handlers of different classes run independently. A reaction that needs the
  result of another reaction handles the event that the other one leads to.

## Do not

| Do not | Use instead |
| --- | --- |
| Write a `@HandleCommand` that loads a Model and saves it | `@Apply` in the command |
| Write a `@HandleQuery` in a class for a query that reads a Model | `@HandleQuery` in the query |
| Load a Model in an event handler, change it and store it | Send a command |
| Invent an event that describes the new state, such as `OrderStatusChanged` | Handle the payload of the command; the Model before and after is in the `Graph<T>` |
| Wait in a handler for a command or query that the same consumer has to handle | `Fluxzero.sendAndForgetCommand`, or a handler in a class with its own `@Consumer`; the wait blocks the consumer and ends in a timeout |
| Check a rule in an event handler | `@AssertLegal`; an event has happened and cannot be refused |
| Keep fields in a handler class that change per message | A `@Stateful` handler |
| Call a handler method of another class | Send the command or query |

## Types

```java
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.tracking.Consumer;
import io.fluxzero.sdk.tracking.handling.HandleCommand;
import io.fluxzero.sdk.tracking.handling.HandleEvent;
import io.fluxzero.sdk.tracking.handling.LocalHandler;
import io.fluxzero.sdk.tracking.handling.Request;
import jakarta.annotation.Nullable;
import org.springframework.stereotype.Component;
```

## More

The other handler annotations (`@HandleNotification`, `@HandleSchedule`, `@HandleError`, `@HandleResult` and the web
ones) are in `/docs/sdk/handlers`. The Javadoc of `HandleMessage` and `Consumer` lists every option.
