# @Parent

`io.fluxzero.sdk.modeling.Parent`

## Purpose

`@Parent` says that a Model belongs to another Model: a shipment to an order, a task to a project. It goes on the
field of the child that holds the ID of the owner. Both stay Models of their own, each with its own commands and
history. The owner has no list of its children, so adding a child never changes or locks the owner.

It is not for a value without identity of its own, such as an address (a field of the Model), and not for a plain
reference to another Model that says nothing about belonging (a typed ID field without `@Parent`).

## A child

```java
@Model
@With
public record Shipment(@EntityId ShipmentId shipmentId, @Parent OrderId orderId, String carrier) {
}

public record ShipOrder(@NotNull ShipmentId shipmentId, @NotNull OrderId orderId, @NotBlank String carrier) {
    @Apply
    Shipment apply() {
        return new Shipment(shipmentId, orderId, carrier);
    }
}
```

This gives, without more code:

| What | How |
| --- | --- |
| The owner as parameter | A command on the child takes the owner in `@Apply` and `@AssertLegal`: `Shipment apply(Shipment shipment, Order order)` |
| The children of an owner | `Fluxzero.loadGraph(orderId).childModels(Shipment.class)`, or a `Graph<Order>` parameter |
| The owner of a child | `Fluxzero.loadGraph(shipmentId).parentModel(Order.class)`, an `Optional` |
| Deleting together | When the owner is deleted, its children are deleted in the same change |
| Rules of the owner | An `@AssertLegal(cascade = true)` rule on the owner also guards its children |

```java
public record GetShipments(@NotNull OrderId orderId) implements Request<List<Shipment>> {
    @HandleQuery
    List<Shipment> handle() {
        return Fluxzero.loadGraph(orderId).childModels(Shipment.class);
    }
}
```

By default the owner does not have to exist when a child is created. Use `required = true` when it must; see
"Rules on the relation".

## The owner with its children as one document

Add `pathInParent` only when the owner is returned or searched together with its children as one nested document.
It names the list under which the children appear.

```java
@Model
public record Shipment(@EntityId ShipmentId shipmentId, @Parent(pathInParent = "shipments") OrderId orderId,
                       String carrier) {
}
```

A query that returns `Fluxzero.loadGraph(orderId)` then gives the order with its shipments under `shipments`:

```json
{"orderId": "o1", "status": "PAID", "shipments": [{"shipmentId": "s1", "orderId": "o1", "carrier": "dhl"}]}
```

Children without `pathInParent` are not in that document. Reading the children with `childModels`, taking the
owner as parameter and deleting together work without it.

## Several owners

A Model can have more than one `@Parent`. With `deleteOnParentDeletion = false` the child stays when that owner is
deleted. An order line belongs to its order, and also points to a product that can disappear from the catalogue:

```java
@Model
public record OrderLine(@EntityId LineId lineId, @Parent OrderId orderId,
                        @Parent(deleteOnParentDeletion = false) ProductId productId, int quantity) {
}
```

## Move a child

Change the ID in an `@Apply`. Nothing else is updated.

```java
public record MoveShipment(@NotNull ShipmentId shipmentId, @NotNull OrderId toOrderId) {
    @Apply
    Shipment apply(Shipment shipment) {
        return shipment.withOrderId(toOrderId);
    }
}
```

## Rules on the relation

These need no `@AssertLegal`. A refused command gets the error in the last column; a test expects it like any other
error: `expectExceptionalResult(ModelErrors.parentNotFound(Order.class))`.

| Rule | Option | Error |
| --- | --- | --- |
| The owner must be named and must exist | `required = true` | `ModelErrors.parentRequired(Order.class)` when the ID is empty, `ModelErrors.parentNotFound(Order.class)` when the owner does not exist |
| An owner has at most a number of these children | `maxChildren = 1` | `ModelErrors.maxChildrenExceeded(Order.class, GiftCard.class)` |
| An owner cannot be deleted while it has these children | `preventParentDeletion = true` | `ModelErrors.parentDeletionBlocked(Order.class, GiftCard.class)` |

```java
@Model
public record GiftCard(@EntityId GiftCardId giftCardId,
                       @Parent(required = true, maxChildren = 1, preventParentDeletion = true) OrderId orderId) {
}
```

## Options

| Attribute | Use it to |
| --- | --- |
| `pathInParent` | Name the list of children in the nested document of the owner |
| `deleteOnParentDeletion` | `false` keeps the child when this owner is deleted |
| `required`, `maxChildren`, `preventParentDeletion` | The rules above |
| `validateAncestors` | `false` takes the child out of the `cascade` rules of the Models above; see `/docs/sdk/deep-dives/assert-legal` |
| `propagateSearch` | `false` keeps the child out of the search of a searchable owner |
| `value`, `types` | Name the owner type when the field is not one typed ID |

## Edge cases

- **Several owners of one kind.** The field can be a collection of IDs, such as `Set<OrderId>`; the Model is then a
  child of each of them, and is deleted when one of them is deleted.
- **The same type as owner.** A Model can have its own type as parent, such as a folder in a folder. A circle is
  refused when the change is stored.
- **An ID that is unique only below the owner.** Use `@EntityId(parentScoped = true)`; see `/docs/sdk/manuals/ids`.
- **On a scheduled payload.** A `@Parent` on the ID field of a scheduled command or schedule cancels it when that
  Model is deleted: `public record ExpireOrder(@Parent OrderId orderId)`.
- **Deleting for good.** `deleteOnParentDeletion` counts when `@Apply` returns `null`. A plan with
  `ModelDeletionCascade.DESCENDANTS` takes every child, including those with `deleteOnParentDeletion = false`; see
  `/docs/sdk/guides/erase-personal-data`.
- **An empty parent.** A `null` ID means the Model has no owner at this moment. It is allowed unless
  `required = true`.

## Do not

| Do not | Instead |
| --- | --- |
| Give the owner a list field of its children | A `@Parent` field on the child, and `Fluxzero.loadGraph` to read them |
| Put the child inside the owner as a nested object | Its own `@Model` with `@Parent` |
| Write a handler that deletes the children when the owner is deleted | Nothing; it is automatic |
| Write an `@AssertLegal` that checks that the owner exists | `required = true` |
| Search for the children of an owner in a rule or in `@Apply` | A `Graph<Order>` parameter |
| Add `pathInParent` to every `@Parent` | Only for a nested document of the owner |

## Types

```java
import io.fluxzero.sdk.modeling.Parent;
import io.fluxzero.sdk.modeling.Graph;
import io.fluxzero.sdk.modeling.ModelErrors;
import io.fluxzero.sdk.Fluxzero;
```

## More

The Javadoc of `io.fluxzero.sdk.modeling.Parent` has the exact contract for search, documents, deletion and
polymorphic owners. Related manuals: `/docs/sdk/manuals/model`, `/docs/sdk/manuals/ids`, `/docs/sdk/manuals/apply`.
