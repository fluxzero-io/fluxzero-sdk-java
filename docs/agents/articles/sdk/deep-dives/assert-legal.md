# @AssertLegal in depth

`io.fluxzero.sdk.modeling.AssertLegal`, `io.fluxzero.sdk.modeling.Parent#validateAncestors`,
`io.fluxzero.sdk.persisting.eventsourcing.Apply#ancestorValidation`, `io.fluxzero.sdk.Fluxzero#assertLegal`

## Purpose

This article has the less common forms of `@AssertLegal`. Start with `/docs/sdk/manuals/assert-legal`; a rule in the
command or on the Model is enough for most cases.

| Need | Use |
| --- | --- |
| A rule about the state after the command | `@AssertLegal(afterHandler = true)` |
| One rule for a value that several commands carry | `@AssertLegal` on the field |
| One rule for a value that commands take from the Model | A rule method that returns that value |
| A child that ignores the `cascade` rules of its parent | `validateAncestors = false` or `ancestorValidation = DISABLED` |
| One error that comes before the others | `priority` |
| Know whether a command is allowed, without executing it | `Fluxzero.assertLegal(command)` |

## A rule about the result

By default a rule sees the Model as it is before the command. With `afterHandler = true` it sees the Model as it
will be after `@Apply`. When the rule refuses, nothing is stored.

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

When an `@InterceptApply` splits a command, this rule sees the state after the last part. An order of 10 that is
changed by `+95` and then by `-10` ends at 95 and is allowed. Without `afterHandler` the rule of the second part
sees 105 and refuses.

## A rule on a field

The rules are `@AssertLegal` methods in the class of the value. They run for every command that has such a field
with `@AssertLegal` on it. A field that is `null` is skipped.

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

## A rule on a returned value

A rule method can return an object. The `@AssertLegal` methods of that object are then checked. Of a collection
every element is checked; `null` is skipped.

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

## A child that ignores the rules of its parent

A rule with `cascade = true` on a Model also guards the Models below it. There are two ways out. Rules in the
command and on the child itself still run.

For every command, on the `@Parent` field. This takes out the child and everything below it:

```java
@Model
public record Return(@EntityId ReturnId returnId, @Parent(validateAncestors = false) OrderId orderId,
                     String reason) {
}
```

For one command, on its `@Apply`:

```java
public record AddTrackingCode(ShipmentId shipmentId, String trackingCode) {
    @Apply(ancestorValidation = AncestorValidation.DISABLED)
    Shipment apply(Shipment shipment) {
        return shipment.withTrackingCode(trackingCode);
    }
}
```

## The order of rules

The first rule that throws decides the error. Rules run in this order:

1. Rules with `cascade = true`, on the Model itself and on the Models above it.
2. Rules in the command.
3. Other rules on the Model.

A rule with a higher `priority` runs before the other rules of 2 and 3, but not before a `cascade` rule. Use it only
when one error must come first:

```java
@AssertLegal(priority = AssertLegal.HIGHEST_PRIORITY)
void assertCouponExists(@Nullable Coupon coupon) {
    if (coupon == null) {
        throw OrderErrors.unknownCoupon;
    }
}
```

## Check a command without executing it

```java
Fluxzero.assertLegal(new ShipOrder(shipmentId, orderId, carrier));
```

This runs the rules and throws the error of the rule that refuses. Nothing is stored or published. It checks less
than sending the command:

- Rules with `afterHandler = true` do not run.
- It does not check whether the Model exists. The rules that need a missing Model are skipped.
- It does not check constraints such as `@NotNull`.

The state can change before the command is sent, so sending it can still fail.

## Edge cases

- **A command that creates a child.** The parent is known only after `@Apply`. Here the rules in the command run
  before the `cascade` rules of the parent.
- **A child that moves to another parent.** The `cascade` rules of the old and the new parent both run. A shipment
  cannot leave a cancelled order when the rule on `Order` refuses changes.
- **A child that does not exist.** A rule that takes its parent is skipped, and the command is refused with
  `Not found`.

## Do not

| Do not | Instead |
| --- | --- |
| Use `afterHandler` for a rule about the current state | A rule without options |
| Give every rule a `priority` | Rules that do not depend on each other |
| Call `Fluxzero.assertLegal` before sending the same command | Send the command; its rules run anyway |

## More

The Javadoc of `AssertLegal` has the exact contract. Rules and changes by another command at the same moment are in
`/docs/sdk/deep-dives/concurrent-commands`, replacing or splitting a command in
`/docs/sdk/manuals/intercept-apply`.
