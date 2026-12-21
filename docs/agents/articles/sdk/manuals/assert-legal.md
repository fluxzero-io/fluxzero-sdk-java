# @AssertLegal

`io.fluxzero.sdk.modeling.AssertLegal`

## Purpose

`@AssertLegal` refuses a command that is not allowed in the current situation: the state of a Model, or who sends
the command. It holds the business rules of the domain. A rule is a method that throws when the command is not
allowed. Fluxzero runs the rules before `@Apply`; when one throws, nothing is stored, no event is published and the
sender receives the error.

It is not for the shape of a command (use validation annotations such as `@NotNull`), not for access by role alone
(use `@RequiresRole`), and not for whether the Model exists (that check is automatic).

## A rule in the command

Put the rule in the command, next to its `@Apply`. Take the Model as parameter and throw the error of that rule.

```java
public record ShipOrder(ShipmentId shipmentId, OrderId orderId, String carrier) {
    @AssertLegal
    void assertPaid(Order order) {
        if (order.status() != OrderStatus.PAID) {
            throw OrderErrors.notPaid;
        }
    }

    @Apply
    Shipment apply() {
        return new Shipment(shipmentId, orderId, carrier);
    }
}
```

The `Shipment` Model uses `@Parent(required = true)` on `orderId`, so an unknown order is refused too.
A rule that takes a missing Model is skipped; the required relation supplies the existence check.

Write one method per rule, each with its own error. The errors of a domain are constants in one interface, so that a
test expects exactly the rule that refused:

```java
public interface OrderErrors {
    IllegalCommandException notPaid = new IllegalCommandException("Only a paid order can be shipped"),
            notYourOrder = new IllegalCommandException("This is not your order");
}
```

```java
fixture.givenCommandsByUser(customer, "/ordering/place-order.json")
        .whenCommandByUser(manager, "/ordering/ship-order.json")
        .expectExceptionalResult(OrderErrors.notPaid);
```

Every rule gets a test that expects its error, and a test in which the command passes.

## What a rule can use

A rule method takes what it needs as parameters. Nothing is loaded by hand.

| Parameter | Gives |
| --- | --- |
| A Model, such as `Order` | The Model that an ID in the command points to, as it is before the command is applied |
| A parent or other ancestor | Found through the `@Parent` fields of that Model |
| `@Nullable` Model | The same, or `null` when it does not exist or the ID in the command is `null`. Without `@Nullable` the rule is skipped when the Model does not exist |
| `UserId` | The ID of the sender; the ID class carries `@SenderId` |
| `Sender` | The sender, when the rule needs more than the ID, such as the role |
| The command, or an interface it implements | For a rule that is not in the command itself |
| `Graph<T>` | The Model with its children, when the rule is about the children |
| `@Association("property")` Model | The Model that this property of the command points to |

A rule about who sends the command:

```java
public record CancelOrder(OrderId orderId) {
    @AssertLegal
    void assertOwnOrder(Order order, Sender sender) {
        if (sender.role() != Role.MANAGER && !order.customerId().equals(sender.userId())) {
            throw OrderErrors.notYourOrder;
        }
    }
}
```

A rule in a command on a child that needs the parent:

```java
public record ChangeCarrier(ShipmentId shipmentId, String carrier) {
    @AssertLegal
    void assertOwnOrder(Order order, UserId senderId) {
        if (!order.customerId().equals(senderId)) {
            throw OrderErrors.notYourOrder;
        }
    }
}
```

A Model parameter is found through the property of the command that has the same name as the ID field of that
Model: `orderId` for `Order`. Use `@Association` only when the property has another name:

```java
public record MergeOrders(OrderId orderId, OrderId intoOrderId) {
    @AssertLegal
    void assertTargetPaid(@Association("intoOrderId") Order target) {
        if (target.status() != OrderStatus.PAID) {
            throw OrderErrors.notPaid;
        }
    }
}
```

## A rule about another Model

A Model that the command only reads may not exist. A rule that takes it without `@Nullable` is then skipped, so a
rule about its state needs no `null` check. That the Model must exist is a rule of its own, with its own error and
its own test:

```java
public record ApplyCoupon(OrderId orderId, CouponId couponId) {
    @AssertLegal
    void assertCouponExists(@Nullable Coupon coupon) {
        if (coupon == null) {
            throw OrderErrors.unknownCoupon;
        }
    }

    @AssertLegal
    void assertCouponNotUsed(Coupon coupon) {
        if (coupon.used()) {
            throw OrderErrors.couponUsed;
        }
    }
}
```

```java
fixture.givenCommandsByUser(customer, "/ordering/place-order.json")
        .whenCommand("/ordering/apply-unknown-coupon.json")
        .expectExceptionalResult(OrderErrors.unknownCoupon);
```

Without `assertCouponExists` a command with an unknown coupon would pass. When the reference is optional, leave that
rule out and take the Model as `@Nullable` in the rules that use it. When `@Apply` takes the Model as parameter
without `@Nullable`, it must exist anyway and the command is refused with `ModelErrors.NOT_FOUND_EXCEPTION`.

## A rule that several commands share

Put the rule on the Model instead of repeating it in each command. Without a command parameter it applies to every
command that changes the Model. To select commands, take an interface of those commands as parameter, or name it in
`allowedClasses` when the method does not use it. The rule does not run for the command that creates the Model:
there is no Model yet.

```java
@Model
public record Order(@EntityId OrderId orderId, UserId customerId, OrderDetails details, OrderStatus status) {
    @AssertLegal(allowedClasses = ChangesOrder.class)
    void assertNotCancelled() {
        if (status == OrderStatus.CANCELLED) {
            throw OrderErrors.cancelled;
        }
    }
}
```

With `cascade = true` the same rule also guards every Model below it. A cancelled order then also refuses a change
to one of its shipments:

```java
@AssertLegal(cascade = true, allowedClasses = ChangesOrder.class)
void assertNotCancelled() { ... }
```

A Model below can leave the cascade. `validateAncestors = false` on its `@Parent` takes that Model and everything
below it out, for every command. `ancestorValidation = AncestorValidation.DISABLED` on an `@Apply` does so for that
command only. Rules in the command and on the Model itself still run.

```java
@Model
public record Return(@EntityId ReturnId returnId, @Parent(validateAncestors = false) OrderId orderId,
                     String reason) {
}
```

```java
public record AddTrackingCode(ShipmentId shipmentId, String trackingCode) {
    @Apply(ancestorValidation = AncestorValidation.DISABLED)
    Shipment apply(Shipment shipment) { ... }
}
```

## Rules that `@Parent` already gives

Some rules about a Model and its parent need no `@AssertLegal`. They are options on the `@Parent` field of the child.

| Rule | Option on `@Parent` | Error of a refused command |
| --- | --- | --- |
| The parent must exist | `required = true` | `ModelErrors.parentRequired(Order.class)` when the ID is empty, `ModelErrors.parentNotFound(Order.class)` when the parent does not exist |
| A parent has at most a number of these children | `maxChildren = 10` | `ModelErrors.maxChildrenExceeded(Order.class, Shipment.class)` |
| A parent cannot be deleted while it has these children | `preventParentDeletion = true` | `ModelErrors.parentDeletionBlocked(Order.class, Shipment.class)` |

A test expects these errors like any other: `expectExceptionalResult(ModelErrors.parentNotFound(Order.class))`.

## A rule about the result

By default a rule sees the Model as it is before the command. With `afterHandler = true` it sees the Model as it
will be after `@Apply`. Use it for a rule about the outcome, such as a limit.

```java
public record IncreaseQuantity(OrderId orderId, int quantity) {
    @AssertLegal(afterHandler = true)
    void assertWithinLimit(Order order) {
        if (order.details().quantity() > 100) {
            throw OrderErrors.aboveLimit;
        }
    }

    @Apply
    Order apply(Order order) {
        return order.withDetails(order.details().withQuantity(order.details().quantity() + quantity));
    }
}
```

## Rules that travel with a value

These two forms are less common. They keep a rule in one place when several commands carry or select the same value.

**On a field of the command.** The rules are `@AssertLegal` methods in the class of that value, and run for every
command that has such a field.

```java
public record ChangeDeliveryAddress(OrderId orderId, @AssertLegal DeliveryAddress address) {
    @Apply
    Order apply(Order order) {
        return order.withDetails(order.details().withAddress(address));
    }
}

public record DeliveryAddress(String street, String country) {
    @AssertLegal
    void assertSameCountryOncePaid(Order order) {
        if (order.status() == OrderStatus.PAID && !country.equals(order.details().address().country())) {
            throw OrderErrors.otherCountry;
        }
    }
}
```

**As return value of a rule method.** The method selects something from the Model; the `@AssertLegal` methods of the
returned object are then checked. A returned collection is checked per element; `null` is skipped.

```java
public record MarkOrderPaid(OrderId orderId) {
    @AssertLegal
    Discount discount(Order order) {
        return order.discount();
    }
}

public record Discount(String code, boolean withdrawn) {
    @AssertLegal
    void assertNotWithdrawn() {
        if (withdrawn) {
            throw OrderErrors.discountWithdrawn;
        }
    }
}
```

## Check without changing anything

`Fluxzero.assertLegal(command)` runs the rules of a command and throws when one refuses. It applies nothing and
publishes nothing. Use it to tell whether a command would be allowed now; a later change can still make it illegal.
Rules with `afterHandler = true` are skipped.

## Order of the rules

A rule with a higher `priority` runs first, whether it is in the command or on the Model. Rules with the same
priority run with those in the command first. The first rule that throws decides the error. Write rules so that the order does not matter, and use `priority` only when one error
must win, such as "does not exist" before a rule about who sends the command. `Coupon` is another Model that the
command only reads:

```java
@AssertLegal(priority = AssertLegal.HIGHEST_PRIORITY)
void assertCouponExists(@Nullable Coupon coupon) {
    if (coupon == null) {
        throw OrderErrors.unknownCoupon;
    }
}
```

## Edge cases

- **Existence.** `@Apply` refuses a command on a missing Model with `ModelErrors.NOT_FOUND_EXCEPTION`, and a create
  of an existing Model with `ModelErrors.ALREADY_EXISTS_EXCEPTION`; no rule is needed for the Model that the command
  changes. For a Model that the command only reads, see "A rule about another Model".
- **Another Model that is not there.** A rule that takes another Model without `@Nullable` is skipped when the ID
  in the command is `null` and when that Model does not exist. A rule that has to refuse then takes the Model as
  `@Nullable`; see "A rule about another Model".
- **A command on a Model that is not there.** A rule that takes the owner of the Model is skipped, and `@Apply`
  refuses the command with `Not found`.
- **Replay.** Rules run when a command is handled, not when a Model is rebuilt from its events. A rule that is added
  later does not refuse what was already stored.
- **A new child and `cascade`.** For a command that creates a child, the parent is known only from the result of
  `@Apply`, so rules in the command run first and decide the error.
- **Changes at the same moment.** Models that a rule receives as parameter are part of what the commit checks, so
  another change in between does not slip past the rule. This does not hold for what a rule reads by a search or
  query.
- **`@InterceptApply`.** A command that is replaced or split is checked per resulting command; see the Javadoc of
  `@AssertLegal` for the exact order.

## Do not

| Do not | Instead |
| --- | --- |
| Put several rules in one method | One method per rule, each with its own error |
| Leave a rule without a test | A test that expects the error of that rule |
| Assume that another Model exists | A rule of its own that takes it as `@Nullable` and throws when it is `null` |
| Check existence | Nothing; it is automatic |
| Write a utility class that asserts | A rule on the Model, on a field of the command or on a returned value |
| Change anything, send a message or call another system in a rule | A rule only reads and throws |
| Load a Model with `Fluxzero.loadModel` in a rule | Take the Model as parameter |
| Throw `IllegalStateException` or another technical exception | A constant from the errors interface of the domain |

## Types

```java
import io.fluxzero.sdk.modeling.AssertLegal;
import io.fluxzero.sdk.modeling.AncestorValidation;
import io.fluxzero.sdk.modeling.Graph;
import io.fluxzero.sdk.modeling.ModelErrors;
import io.fluxzero.sdk.tracking.handling.Association;
import io.fluxzero.sdk.tracking.handling.IllegalCommandException;
import jakarta.annotation.Nullable;   // comes with the SDK; any annotation named Nullable works
```

## More

The Javadoc of `io.fluxzero.sdk.modeling.AssertLegal` has the exact contract for ordering, nested rules, conflicts
and intercepted commands. For the same rule as a walkthrough, see `/docs/sdk/essentials/example-app`.
