# Handlers

`io.fluxzero.sdk.tracking.handling.HandleCommand`, `io.fluxzero.sdk.tracking.handling.HandleEvent`

## Purpose

A handler is a method that receives a message and does something with it. Most work needs none: a command that
changes a Model has `@Apply`, and a query answers itself. A handler class is for the two things that remain: doing
something after a fact (`@HandleEvent`), and a command that does something other than changing a Model
(`@HandleCommand`).

A handler class is a plain class with handler methods. It holds no data between messages; a handler that has to
remember something is a `@Stateful` handler.

## React after something happened

```java
public class OrderNotifier {
    @HandleEvent
    void handle(MarkOrderPaid event, Order order) {
        Fluxzero.sendAndForgetCommand(new NotifyCustomer(order.customerId(), "Your order is paid"));
    }
}
```

An applied command is the event, so the handler takes the command type. It is only called when the command changed
a Model. The `Order` parameter is the order after that change, found by the ID in the event.

A reaction that changes something sends a command. The handler does not change a Model itself.

| Need | Use |
| --- | --- |
| One kind of event | A parameter of that type |
| Several kinds of events | A parameter of an interface or superclass they share, such as `handle(OrderEvent event)` |
| Every change of a Model and the Models below it | A `Graph<T>` as the only parameter; see `/docs/sdk/manuals/graph` |
| A fact that is not a change of a Model | Publish it with `Fluxzero.publishEvent(new PaymentReceived(orderId))` and handle that type |
| The Model, the sender, the time | Parameters; see `/docs/sdk/manuals/parameters` |

Every handler class that has a method for an event gets that event. They do not know of each other.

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
        return mailer.send(command.email(), order);
    }
}
```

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

## Options

| Need | Use |
| --- | --- |
| A handler class with its own position in the log, its own threads or its own error handling | `@Consumer(name = "notifications")` on the class; see `/docs/sdk/tracking` |
| A handler that is called where the message is sent, in the same thread | `@LocalHandler` on the class or method |
| A command handler whose result nobody waits for | `@HandleCommand(passive = true)` |
| Switch a handler off | `disabled = true` on the annotation |

## Edge cases

- **A Model parameter in a command handler.** When the Model does not exist, the command fails with a technical
  `IllegalStateException`, not with `Not found`. Take the Model as `@Nullable` and throw the error of the feature,
  as in the example.
- **A passive command handler in a test.** `whenCommand` waits for a result, and a passive handler gives none, so
  the test fails with a timeout. Send the command with `whenExecuting(fluxzero ->
  Fluxzero.sendAndForgetCommand(command))`.
- **A handler that fails.** A failing event handler does not undo the command that led to the event; the command
  has succeeded and the event stays. What happens to the failed message is set by the error handling of the
  consumer; see `/docs/sdk/tracking`.
- **An event can arrive more than once.** A handler is called again after a failure or a restart at the wrong
  moment. Make the reaction safe to repeat, for example a command that does nothing when the work is done.
- **The order between handlers.** Handlers of different classes run independently. A reaction that needs the
  result of another reaction handles the event that the other one leads to.

## Do not

| Do not | Use instead |
| --- | --- |
| Write a `@HandleCommand` that loads a Model and saves it | `@Apply` in the command |
| Write a `@HandleQuery` in a class for a query that reads a Model | `@HandleQuery` in the query |
| Change a Model in an event handler | Send a command |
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
```

## More

The other handler annotations (`@HandleNotification`, `@HandleSchedule`, `@HandleError`, `@HandleResult` and the web
ones) are in `/docs/sdk/handlers`. The Javadoc of `HandleMessage` and `Consumer` lists every option.
