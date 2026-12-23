# Typed IDs

`io.fluxzero.sdk.modeling.Id`, `io.fluxzero.sdk.modeling.EntityId`

## Purpose

Every Model has an ID of its own type, such as `OrderId` for `Order`. The type says which Model the ID points to.
Fluxzero uses it to find the Model for a command, a rule or a query, and the compiler refuses an `OrderId` where a
`ShipmentId` is expected. A `String` or `UUID` gives neither.

## An ID class

One small class per Model that extends `Id<T>`, with a constructor that takes a `String`. The Model marks its ID
field with `@EntityId`.

```java
public class OrderId extends Id<Order> {
    public OrderId(String id) {
        super(id);
    }
}

@Model
public record Order(@EntityId OrderId orderId, UserId customerId, OrderStatus status) {
}
```

A command names the Model by a property with the same name as the ID field of the Model. Nothing else is needed for
Fluxzero to find the Model:

```java
public record MarkOrderPaid(@NotNull OrderId orderId) {
    @Apply
    Order apply(Order order) {
        return order.withStatus(OrderStatus.PAID);
    }
}
```

In JSON an ID is a string: `{"orderId": "o1"}`.

The value of an ID is unique over all Models of the application, not only within its own type. Generated IDs are.
A create with an ID that a Model of another type has is refused with `ID 'o1' is already used by an order.`, and an
ID without a value with a `ValidationException`.
For IDs with a meaning, see "An ID with a meaning".

## A new ID

Generate the ID where the command is created, such as a web endpoint or a handler. The command carries it.

```java
@HandlePost
OrderId placeOrder(OrderDetails details) {
    OrderId orderId = Fluxzero.generateId(OrderId.class);
    Fluxzero.sendCommandAndWait(new PlaceOrder(orderId, details));
    return orderId;
}
```

## An ID with a meaning

An ID can be a value from the domain, such as an email address or an order number. Pass `false` as second argument
when upper and lower case are the same ID:

```java
public class CustomerId extends Id<Customer> {
    public CustomerId(String email) {
        super(email, false);
    }
}
```

A second `RegisterCustomer` for `alice@example.com` is then refused with `ModelErrors.ALREADY_EXISTS_EXCEPTION`,
also when the first one was for `Alice@Example.com`.

A value with a meaning can also occur as the ID of another Model type, such as invoice 7 and order 7. The second
one is then refused, as above. Give such an ID class a prefix; it is used for storing only, and the value in
commands and JSON stays `7`:

```java
public class InvoiceId extends Id<Invoice> {
    public InvoiceId(String id) {
        super(id, "invoice-");
    }
}
```

## A second identifier

A field with `@Alias` also finds the Model, next to its ID. Use it for a number that people use, such as an invoice
number, while the Model keeps its generated ID.

```java
@Model
public record Invoice(@EntityId InvoiceId invoiceId, @Alias String invoiceNumber) {
}

public record GetInvoiceByNumber(@NotBlank String invoiceNumber) implements Request<Invoice> {
    @HandleQuery
    Invoice handle() {
        return Fluxzero.<Invoice>loadModel(invoiceNumber).get();
    }
}
```

An alias is unique over all Models, like an ID. When the value of the field changes, the old value no longer finds
the Model.

## Point to another Model

A field of another ID type is a reference. A reference in a command lets `@Apply` and `@AssertLegal` take that Model
as parameter. A reference in a Model says nothing about ownership; put `@Parent` on it when the Model belongs to
the other one. See `/docs/sdk/manuals/parent`.

```java
public record ApplyCoupon(@NotNull OrderId orderId, @NotNull CouponId couponId) {
    @AssertLegal
    void assertNotUsed(Coupon coupon) { ... }
}
```

## An ID that is unique only below a parent

When an ID only has meaning within its owner, such as line 1 of an order, set `parentScoped = true`. The same ID can
then exist below two parents.

```java
@Model
public record Note(@EntityId(parentScoped = true) NoteId noteId, @Parent OrderId orderId, String text) {
}
```

## The ID of the sender

The ID class of users carries `@SenderId`. A parameter of that type in `@Apply`, `@AssertLegal` or a handler method
then receives the ID of the user who sent the message. Never put the sender's ID in a command or query.

```java
@SenderId
public class UserId extends Id<UserProfile> {
    public UserId(String id) {
        super(id);
    }
}
```

## Edge cases

- **A command that names the Model by its alias.** A command with a property that holds the alias finds the
  Model, as one with the ID does: `UseVoucher(String code)` finds the voucher whose `@Alias` field has that code.
- **A `String` as ID.** The type of the ID is what finds the Model for a command and its rules. Use a typed ID,
  also for a Model that is never referred to by another.
- **A Model with exactly one companion.** A Model that uses the ID of its owner as its own ID, such as the status of
  an order, puts `@EntityId` and `@Parent` on the same field; see the Javadoc of `EntityId`.
- **A field that can hold IDs of several types.** Declare it as `Id<?>`; it is then stored with the name of its
  Model. See the Javadoc of `Id`.

## Do not

| Do not | Instead |
| --- | --- |
| Use `String`, `UUID` or `long` as the ID of a Model | A class that extends `Id<T>` |
| Generate an ID in `@Apply` | `Fluxzero.generateId(OrderId.class)` where the command is created |
| Use `UUID.randomUUID()` | `Fluxzero.generateId(...)` |
| Put the sender's user ID in a command or query | A `UserId` parameter |
| Share one ID class between two Models | One ID class per Model |
| Use a meaningful value as ID of two Model types without a prefix | A prefix in the ID class, or a generated ID with an `@Alias` |
| Add `@Association` when the property has the name of the ID field | Nothing; it is found by its name |

## Types

```java
import io.fluxzero.sdk.modeling.Id;
import io.fluxzero.sdk.modeling.EntityId;
import io.fluxzero.sdk.modeling.Alias;
import io.fluxzero.sdk.modeling.ModelErrors;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.tracking.handling.authentication.SenderId;
```

## More

The Javadoc of `io.fluxzero.sdk.modeling.Id` and `io.fluxzero.sdk.modeling.EntityId` has the exact contract for
prefixes, case, serialization and parent-scoped IDs. Related manuals: `/docs/sdk/manuals/model`,
`/docs/sdk/manuals/parent`.
