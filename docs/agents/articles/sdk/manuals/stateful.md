# @Stateful

`io.fluxzero.sdk.tracking.handling.Stateful`

## Purpose

A `@Stateful` class is a handler that remembers. An instance is stored after it handled a message and loaded again
for the next message that belongs to it. Use it for three things:

| Need | Example below |
| --- | --- |
| A process that waits for several messages, often with an outside system | `PaymentProcess` |
| Handlers that are added and removed while the application runs | `AlertChannel` |
| A view of the data that the Models do not give | `OrderTimeline` |

A Model is state that commands change; it does nothing by itself. A stateful handler acts: it reacts to messages and
keeps what it needs for that. Facts of the business stay in Models.

## A process over several messages

A payment is a Model with the order as its parent. The process starts when a payment is requested, creates the
payment at the payment provider, and waits for the provider's answer.

```java
@Stateful
public record PaymentProcess(@EntityId PaymentId paymentId, @Association String pspReference) {
    @HandleEvent
    static PaymentProcess on(RequestPayment event) {
        String pspReference = Fluxzero.sendCommandAndWait(new CreatePspPayment(event.paymentId(), event.amount()));
        Fluxzero.schedule(new PaymentTimedOut(event.paymentId()), Duration.ofMinutes(30));
        return new PaymentProcess(event.paymentId(), pspReference);
    }

    @HandleEvent
    PaymentProcess on(PspPaymentConfirmed event) {
        Fluxzero.sendCommandAndWait(new ConfirmPayment(paymentId));
        return null;
    }

    @HandleEvent
    PaymentProcess on(PspPaymentFailed event) {
        Fluxzero.sendCommandAndWait(new FailPayment(paymentId));
        return null;
    }

    @HandleSchedule
    PaymentProcess on(PaymentTimedOut schedule) {
        Fluxzero.sendCommandAndWait(new FailPayment(paymentId));
        return null;
    }
}
```

| Part | What it does |
| --- | --- |
| A static handler method | Starts an instance: what it returns is stored |
| `@EntityId` | The ID under which the instance is stored. A message with a property of that name and value reaches it |
| `@Association` on a field | The same for another field: `PspPaymentConfirmed(String pspReference)` reaches the instance with that reference |
| An instance handler method | Handles a message for the instance. What it returns replaces what was stored; `null` deletes the instance |

The process connects two things that do not know each other's identifiers. The payment provider speaks of its own
reference; the application speaks of a payment. Only the process holds both, so the `Payment` Model and its commands
stay free of the provider. `RequestPayment`, `ConfirmPayment` and `FailPayment` are commands of the `Payment`
Model; `CreatePspPayment` is a command whose handler calls the provider.

The process waits for its commands with `sendCommandAndWait`. When the command fails, the method fails with it
and the process stays stored, so a later message for it, such as a second delivery by the provider, tries again.
With `sendAndForgetCommand` the process would be deleted while the payment was never confirmed.

The timeout is a message that the process schedules for itself. It carries the payment ID, so it comes back to the
same instance. When the process is already done and deleted, the schedule finds no instance and nothing happens.

## Handlers that come and go

```java
@Stateful
public record AlertChannel(@EntityId String channelId, String kind) {
    @HandleEvent
    static AlertChannel on(AddAlertChannel event) {
        return new AlertChannel(event.channelId(), event.kind());
    }

    @HandleEvent
    AlertChannel on(RemoveAlertChannel event) {
        return null;
    }

    @HandleEvent
    @Association(always = true)
    void on(IssueRaised event) {
        Fluxzero.sendAndForgetCommand(new SendAlert(kind, event.text()));
    }
}
```

Each stored instance is a handler. With a channel for Slack and one for email, a raised issue is sent to both; with
no channel, to none. `@Association(always = true)` on a method gives the message to every stored instance. Every
instance is loaded for it, so use it only when there are few.

## A view

```java
@Stateful
public record OrderTimeline(@EntityId OrderId orderId, List<String> steps) {
    @HandleEvent
    static OrderTimeline on(PlaceOrder event) {
        return new OrderTimeline(event.orderId(), List.of("placed"));
    }

    @HandleEvent
    OrderTimeline on(MarkOrderPaid event) {
        return add("paid");
    }

    @HandleEvent
    OrderTimeline on(CancelOrder event) {
        return add("cancelled");
    }
}
```

A query finds the view with search:

```java
public record GetOrderTimeline(@NotNull OrderId orderId) implements Request<OrderTimeline> {
    @HandleQuery
    OrderTimeline handle() {
        return Fluxzero.search(OrderTimeline.class).match(orderId, "orderId").fetchFirstOrNull();
    }
}
```

## Options

| Need | Use |
| --- | --- |
| The property in the message has another name than the field | `@Association("reference")` on the field |
| Only one message names the value differently | `@Association("externalCode")` on the handler method: that property is compared with the associated fields |
| The value is not in the payload but in a parameter | `@Association("userId") Sender sender` on the parameter: the instance whose `userId` field equals the sender's |
| Every stored instance gets the message | `@Association(always = true)` on the handler method |
| Its own consumer | `@Consumer(name = "payments")` on the class; see `/docs/sdk/manuals/consumers` |
| Register the class | In a Spring application it is found by itself; in a test pass the class: `TestFixture.create(PaymentProcess.class)` |

## Edge cases

- **A message for which no instance exists.** An instance method is not called and there is no error. A static
  method is only called when no instance was reached, so it starts an instance once.
- **A method that returns nothing.** A `void` method leaves the stored instance as it was. A returned value of
  another type, such as a `Duration` from a schedule handler, does not change it either.
- **More than one instance.** A message reaches every instance that it is associated with, of every stateful class.
  A method may return a collection of instances to split one into several.
- **An `@Association` on a Model parameter.** There it selects the Model, as in a rule; it does not select the
  instance.
- **The effect and the stored state.** The instance is stored after the method returns. A command that the method
  sends is on its way before that. When the method fails, nothing is stored or deleted: the instance stays as it
  was.
- **Order between instances.** Messages with the same value for the routing key are handled in order. For other
  settings of the consumer see the Javadoc of `Consumer`.

## Do not

| Do not | Use instead |
| --- | --- |
| Keep business facts in a stateful handler | A `@Model` |
| Put the identifier of an outside system in a Model | A process that holds both identifiers |
| Call the outside system in the stateful handler itself | A command whose handler makes the call |
| Build a view that repeats a Model | Read the Model, or its `Graph<T>` |
| Change fields of the instance in place | Return a new instance |
| Let a command change a stateful handler directly | A command changes a Model; the handler follows the event |
| Keep a finished process | Return `null` |
| Use a stateful handler for one reaction to one event | A plain handler; see `/docs/sdk/manuals/handlers` |

## Types

```java
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.modeling.EntityId;
import io.fluxzero.sdk.tracking.handling.Association;
import io.fluxzero.sdk.tracking.handling.HandleEvent;
import io.fluxzero.sdk.tracking.handling.HandleSchedule;
import io.fluxzero.sdk.tracking.handling.Stateful;
```

## More

The Javadoc of `Stateful` and `Association` describes the other options, such as `commitInBatch` and association
paths. `@Member` inside a stateful handler is in `/docs/sdk/sagas/members-and-lifecycle`. Views are in
`/docs/sdk/search/current-projections`, and scheduling is in `/docs/sdk/manuals/scheduling`. How the answer of an
outside system comes in is in `/docs/sdk/guides/receive-webhooks`.
