# @Apply

`io.fluxzero.sdk.persisting.eventsourcing.Apply`

## Purpose

`@Apply` changes a Model: it creates, updates or deletes it. The method takes the current state and returns the new
state. Put it in the command. Fluxzero then handles the command by itself: it finds the Model through the typed ID
in the command, runs the `@AssertLegal` rules, calls `@Apply`, stores the result and publishes the payload of the
command as event. No handler is written, and no event type is written either: the event is what was asked and
done, and what it changed is read from the Model before and after.

It is not for refusing a command (use `@AssertLegal`), and not for work besides the change, such as sending a
message or calling another system (react to the event in a handler).

## A change in the command

The parameters and the return value decide what the method does.

| Purpose | Signature | When the Model |
| --- | --- | --- |
| Create | `Order apply()` | does not exist yet; otherwise `ModelErrors.ALREADY_EXISTS_EXCEPTION` |
| Update | `Order apply(Order order)` | exists; otherwise a `NotFoundException` |
| Delete | `Order apply(Order order)` that returns `null` | exists |
| Create or update | `Stock apply(@Nullable Stock stock)` | either |

```java
public record PlaceOrder(@NotNull OrderId orderId, @NotNull @Valid OrderDetails details) {
    @Apply
    Order apply(UserId customerId, Instant timestamp) {
        return new Order(orderId, customerId, details, OrderStatus.AWAITING_PAYMENT, timestamp);
    }
}

public record ChangeOrderDetails(@NotNull OrderId orderId, @NotNull @Valid OrderDetails details) {
    @Apply
    Order apply(Order order) {
        return order.withDetails(details);
    }
}

public record MarkOrderPaid(@NotNull OrderId orderId) {
    @Apply
    Order apply(Order order) {
        return order.withStatus(OrderStatus.PAID);
    }
}

public record RemoveOrder(@NotNull OrderId orderId) {
    @Apply
    Order apply(Order order) {
        return null;
    }
}

public record SetStock(@NotNull ProductId productId, int quantity) {
    @Apply
    Stock apply(@Nullable Stock stock) {
        return new Stock(productId, quantity);
    }
}
```

The Model is an immutable record; return a new value. A command that leaves the Model as it was publishes no event.
The descriptive data of a Model is one value, such as `OrderDetails`, that the command carries as a whole; see
`/docs/sdk/manuals/model`.

A test gives earlier commands and expects the event:

```java
fixture.givenCommandsByUser(customer, "/ordering/place-order.json")
        .whenCommand("/ordering/mark-order-paid.json")
        .expectEvents("/ordering/mark-order-paid.json");
```

## What the method can use

The method takes what it needs as parameters. Nothing is loaded by hand.

| Parameter | Gives |
| --- | --- |
| The Model that is changed, such as `Order` | Its current state |
| Another Model | A Model that an ID in the command points to. The command only reads it. It must exist; otherwise a `NotFoundException` |
| A parent or other ancestor | Found through the `@Parent` fields of the Model that is changed. It must exist |
| `@Nullable` Model | The same, or `null` when the Model does not exist or the ID in the command is `null` |
| `UserId` | The ID of the sender; the ID class carries `@SenderId` |
| `Instant` | The time of the command |
| `Graph<T>` | The Model with its children, when the change depends on the children or changes them |
| `@Association("property")` Model | The Model that this property of the command points to |

A Model parameter is found through the property of the command that has the same name as the ID field of that
Model: `orderId` for `Order`. Use `@Association` only when the property has another name. With two parameters of the
same Model type, the one without `@Association` is the Model that the command changes.

A new child reads its parent through the ID in the command:

```java
public record ShipOrder(@NotNull ShipmentId shipmentId, @NotNull OrderId orderId, @NotBlank String carrier) {
    @Apply
    Shipment apply(Order order) {
        return new Shipment(shipmentId, orderId, carrier, order.details().address());
    }
}
```

A change of a child reads the parent through `@Parent`; the command has no `orderId`:

```java
public record ChangeCarrier(@NotNull ShipmentId shipmentId, @NotBlank String carrier) {
    @Apply
    Shipment apply(Shipment shipment, Order order) {
        return shipment.withCarrier(carrier).withAddress(order.details().address());
    }
}
```

An optional reference is `@Nullable`; `couponId` may be `null`:

```java
public record PlaceOrder(@NotNull OrderId orderId, @NotNull @Valid OrderDetails details, CouponId couponId) {
    @Apply
    Order apply(@Nullable Coupon coupon, UserId customerId, Instant timestamp) {
        Decimal discount = coupon == null ? null : coupon.discount();
        return new Order(orderId, customerId, details, OrderStatus.AWAITING_PAYMENT, timestamp, discount);
    }
}
```

Two Models of the same type:

```java
public record CopyDetails(@NotNull OrderId orderId, @NotNull OrderId fromOrderId) {
    @Apply
    Order apply(Order order, @Association("fromOrderId") Order from) {
        return order.withDetails(from.details());
    }
}
```

## Several Models in one command

Write one `@Apply` method per Model that changes. All changes are stored together or not at all, and one event is
published.

```java
public record RedeemCoupon(@NotNull OrderId orderId, @NotNull CouponId couponId) {
    @Apply
    Order apply(Order order, Coupon coupon) {
        return order.withDiscount(coupon.discount());
    }

    @Apply
    Coupon apply(Coupon coupon) {
        return coupon.withUsed(true);
    }
}
```

When the number of Models is not fixed, return a collection of Models that were read through a `Graph`:

```java
public record CancelShipments(@NotNull OrderId orderId) {
    @Apply
    List<Shipment> apply(Graph<Order> order) {
        return order.childModels(Shipment.class).stream().map(shipment -> shipment.withCancelled(true)).toList();
    }
}
```

## A change on the Model

`@Apply` can also be a method of the Model that takes the command. Use it when the Model is the better place to read
the change, such as one transition that several commands share through an interface. A method that creates the Model
is `static`.

```java
@Model
public record Order(@EntityId OrderId orderId, UserId customerId, OrderDetails details, OrderStatus status) {
    @Apply
    static Order create(ImportOrder command) {
        return new Order(command.orderId(), command.customerId(), command.details(), OrderStatus.PAID);
    }

    @Apply
    Order apply(ChangeOrderDetails command) {
        return withDetails(command.details());
    }
}
```

When the command and the Model both have an `@Apply`, the one in the command runs first and the one on the Model
receives its result.

## A handler that owns the command

A command with `@Apply` needs no handler. Write one only when the caller needs a result or the command needs more
than the change, and call `Fluxzero.assertAndApply(command)` once in it. It runs the rules and the change.

```java
public class Checkout {
    @HandleCommand
    String handle(PlaceOrder command) {
        Fluxzero.assertAndApply(command);
        return "confirmed " + command.orderId();
    }
}
```

## Options

Leave these at their defaults unless a requirement names them.

| Attribute | Use it to |
| --- | --- |
| `conflictPolicy` | Choose what happens when another command changed the Model at the same moment; by default the command is evaluated again on the new state |
| `ancestorValidation` | `AncestorValidation.DISABLED` takes this change out of the `@AssertLegal(cascade = true)` rules of the Models above |
| `eventPublication`, `publicationStrategy` | Change whether and how the command is published as event |
| `automaticHandling` | Switch off the handling without a handler for this change |
| `graphProjectionCompletion` | Let the result of the command wait for stored Graph projections |
| `disableCompatibilityCheck` | Switch off the check that the Model exists or does not exist |

## Edge cases

- **Replay.** `@Apply` runs again whenever the Model is rebuilt from its events. It may only use the command and its
  parameters. Do not search, call another system, read the clock or generate an ID in it. Take the time as
  `Instant` parameter, and generate an ID where the command is created.
- **Publishing is refused.** A message or metric published from `@Apply` makes the command fail with
  `FZ-SDK-0011`, and nothing is stored. With `TestFixture.createAsync` the result is a technical error and the
  details are in the log.
- **The sender.** Take the sender's ID as `UserId` parameter: it is stored with the event. `Sender` works too and
  gives the user as it was then, but every rebuild has to load that user again for each event.
- **An empty ID.** When the ID of a Model that `@Apply` needs is `null` in the command, the command fails with a
  `ValidationException`, such as `The ID of the order is required.` For a Model that may be absent, make the
  parameter `@Nullable`.
- **Changes at the same moment.** The Models that the method receives are part of what is stored together, so a
  change in between is not overwritten.
- **Only what is returned changes.** A Model that is a parameter is read. To change it too, return it from an
  `@Apply` method of its own.
- **A handler that does not take over.** A command is applied twice when its handler has
  `@LocalHandler(logMessage = true)` or runs in another application. Set
  `@Apply(automaticHandling = AutomaticModelHandling.DISABLED)` for such a command.
- **A Model from a collection.** A returned collection may not contain `null`; delete a Model from a `Graph` with
  `Graph.delete()`.

## Do not

| Do not | Instead |
| --- | --- |
| Refuse the command in `@Apply` | A rule with `@AssertLegal`; see `/docs/sdk/manuals/assert-legal` |
| Check whether the Model exists | Nothing; the signature decides it |
| Write a `@HandleCommand` that loads the Model and changes it | `@Apply` in the command |
| Load a Model with `Fluxzero.loadModel` in `@Apply` | Take the Model as parameter |
| Change the Model in place or return `void` | Return a new value of the Model |
| Put the sender or the time in the command | A `UserId` and an `Instant` parameter |
| Give the command a separate field for every piece of descriptive data | The details value of the Model, such as `OrderDetails` |
| Publish a command, event, custom message or metric from `@Apply` | A handler of the event; `@Deadline` for delayed work |

## Types

```java
import io.fluxzero.sdk.persisting.eventsourcing.Apply;
import io.fluxzero.sdk.modeling.AncestorValidation;
import io.fluxzero.sdk.modeling.Graph;
import io.fluxzero.sdk.modeling.ModelErrors;
import io.fluxzero.sdk.tracking.handling.Association;
import jakarta.annotation.Nullable;   // comes with the SDK; any annotation named Nullable works
```

## More

The Javadoc of `io.fluxzero.sdk.persisting.eventsourcing.Apply` has the exact contract for collections, the order of
command and Model methods, and each option. For conflicts between commands see
`/docs/sdk/deep-dives/concurrent-commands`. For the same constructs in one application, see
`/docs/sdk/essentials/example-app`.
