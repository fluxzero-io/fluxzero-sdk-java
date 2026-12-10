# @Stateful

`io.fluxzero.sdk.tracking.handling.Stateful`

## Purpose

A `@Stateful` class is a handler that remembers. An instance is stored after it handled a message and loaded again
for the next message that belongs to it. Use it for two things: a view of the data that the Models do not give, and
a process that waits for several messages before it is done.

A Model is state that commands change; it does nothing by itself. A stateful handler acts: it reacts to events and
keeps what it needs for that. Facts of the business stay in Models.

## A view

```java
@Stateful
public record OrderTimeline(@EntityId @Association OrderId orderId, List<String> steps) {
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

| Part | What it does |
| --- | --- |
| A static handler method | Creates an instance: what it returns is stored |
| `@Association` on a field | An event reaches the instance whose field has the value of the property with the same name in the event |
| An instance handler method | Changes the instance: what it returns replaces what was stored |
| `@EntityId` | The ID under which the instance is stored |

A query finds the view with search:

```java
public record GetOrderTimeline(@NotNull OrderId orderId) implements Request<OrderTimeline> {
    @HandleQuery
    OrderTimeline handle() {
        return Fluxzero.search(OrderTimeline.class).match(orderId, "orderId").fetchFirstOrNull();
    }
}
```

## A process over several messages

```java
@Stateful
public record PaymentProcess(@EntityId OrderId orderId, @Association String paymentReference) {
    @HandleEvent
    static PaymentProcess on(PaymentRequested event) {
        return new PaymentProcess(event.orderId(), event.paymentReference());
    }

    @HandleEvent
    PaymentProcess on(PaymentConfirmed event) {
        Fluxzero.sendAndForgetCommand(new MarkOrderPaid(orderId));
        return null;
    }

    @HandleEvent
    PaymentProcess on(PaymentFailed event) {
        Fluxzero.sendAndForgetCommand(new CancelAnyOrder(orderId));
        return null;
    }
}
```

The process connects two things that do not know each other's identifiers: the payment provider speaks of a
payment reference, the shop of an order. The instance holds both. It starts with the first event, waits, and
returns `null` when it is done, which deletes it.

## Options

| Need | Use |
| --- | --- |
| The property in the event has another name | `@Association("pspReference")` on the field |
| Several properties can reach the instance | `@Association` on each of those fields |
| A timeout while waiting | Schedule a message in the first handler and handle it with `@HandleSchedule`; see `/docs/sdk/scheduling` |
| Register the class | In a Spring application it is found by itself; in a test pass the class: `TestFixture.create(PaymentProcess.class)` |

## Edge cases

- **An event for which no instance exists.** It is ignored without an error. An event that should have started an
  instance needs a static method.
- **A value that is not in the event.** An association goes by a property of the event. A value that the event
  does not carry, such as the sender, cannot select an instance; take the property up in the event, or key the
  handler by a property that the events do have.
- **A method that returns nothing.** A `void` method leaves the stored instance as it was. Return the new instance
  to change it and `null` to delete it.
- **More than one instance.** An event reaches every instance that it is associated with, of every stateful class.

## Do not

| Do not | Use instead |
| --- | --- |
| Keep business facts in a stateful handler | A `@Model` |
| Build a view that repeats a Model | Read the Model, or its `Graph<T>` |
| Change fields of the instance in place | Return a new instance |
| Let a command change a stateful handler directly | A command changes a Model; the handler follows the event |
| Keep a finished process | Return `null` |

## Types

```java
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.modeling.EntityId;
import io.fluxzero.sdk.tracking.handling.Association;
import io.fluxzero.sdk.tracking.handling.HandleEvent;
import io.fluxzero.sdk.tracking.handling.Stateful;
```

## More

The Javadoc of `Stateful` and `Association` describes returning several instances, associations on methods and
the other options. Longer processes are in `/docs/sdk/sagas`, and views in `/docs/sdk/search/current-projections`.
