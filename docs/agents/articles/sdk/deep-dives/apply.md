# @Apply in depth

`io.fluxzero.sdk.persisting.eventsourcing.Apply`

## Purpose

This article has the less common forms of `@Apply`. Start with `/docs/sdk/manuals/apply`; create, update and delete
in the command are enough for most cases.

| Need | Use |
| --- | --- |
| Change Models when their number is not fixed | An `@Apply` that returns a collection |
| Delete Models when their number is not fixed | An `@InterceptApply` that returns deleted Graphs |
| Read a second Model of the same type | `@Association` on that parameter |
| Change the parent when the command only has the ID of the child | The parent as parameter and as return type |
| One change for several commands | `@Apply` on the Model |
| Another way of publishing, storing or handling conflicts | An option of `@Apply` |

## A number of Models that is not fixed

Return a collection. All Models in it are stored together, with one event.

```java
public record CancelShipments(OrderId orderId) {
    @Apply
    List<Shipment> apply(Graph<Order> order) {
        return order.childModels(Shipment.class).stream().map(shipment -> shipment.withCancelled(true)).toList();
    }
}
```

Read the Models that are changed through the `Graph`, as here. A Model that was not read is created; when it exists
already, the command fails and nothing is stored. An empty collection changes nothing and publishes no event.

A collection may not contain `null`, so an `@Apply` cannot delete this way. Use `@InterceptApply`:

```java
public record RemoveShipments(OrderId orderId) {
    @InterceptApply
    List<Graph<Shipment>> remove(Graph<Order> order) {
        return order.children(Shipment.class).stream().map(Graph::delete).toList();
    }
}
```

This also publishes one event, `RemoveShipments`. When every shipment needs an event of its own, return a list of
`RemoveShipment` commands instead; see `/docs/sdk/manuals/intercept-apply`.

## Two Models of the same type

The parameter without `@Association` is the Model that the command changes. The other one names the property of the
command that has its ID.

```java
public record CopyDetails(OrderId orderId, OrderId fromOrderId) {
    @Apply
    Order apply(Order order, @Association("fromOrderId") Order from) {
        return order.withDetails(from.details());
    }
}
```

## The parent without its ID in the command

A command that has only the ID of a child can also change the parent. The parent is found through the `@Parent`
field of the child, also when the same command deletes that child.

```java
public record RemoveShipment(ShipmentId shipmentId) {
    @Apply
    Shipment apply(Shipment shipment) {
        return null;
    }

    @Apply
    Order apply(Order order) {
        return order.withShipmentCount(order.shipmentCount() - 1);
    }
}
```

## A change on the Model

`@Apply` can be a method of the Model that takes the command. Use it when several commands share one change through
an interface. A method that creates the Model is `static`.

```java
public interface ChangesDetails {
    OrderDetails details();
}

@Model
public record Order(@EntityId OrderId orderId, OrderDetails details, OrderStatus status) {
    @Apply
    static Order create(ImportOrder command) {
        return new Order(command.orderId(), command.details(), OrderStatus.PAID);
    }

    @Apply
    Order apply(ChangesDetails command) {
        return withDetails(command.details());
    }
}
```

When the command and the Model both have an `@Apply`, the one in the command runs first and the one on the Model
receives its result.

A test with `TestFixture.createAsync()` does not find an `@Apply` that is only on the Model. Pass the class of the
Model: `TestFixture.createAsync(Order.class)`. `TestFixture.create()` finds it by itself.

## Options

Leave these at their defaults unless a requirement names them.

| Option | What it does |
| --- | --- |
| `conflictPolicy` | Another command changed the Model at the same moment. By default the command is evaluated again on the new state; with `ModelConflictPolicy.FAIL` it fails. See `/docs/sdk/deep-dives/concurrent-commands` |
| `eventPublication = EventPublication.ALWAYS` | Publishes the event also when the Model stays the same |
| `publicationStrategy = EventPublicationStrategy.STORE_ONLY` | Stores the change without publishing it; no event handler sees it |
| `automaticHandling = AutomaticModelHandling.DISABLED` | The command is not handled without a handler |
| `ancestorValidation = AncestorValidation.DISABLED` | Skips the `cascade` rules of the Models above; see `/docs/sdk/deep-dives/assert-legal` |
| `graphProjectionCompletion = GraphProjectionCompletion.AWAIT` | The result of the command waits until stored Graph projections have the change |
| `disableCompatibilityCheck = true` | A create of a Model that exists, or an update of one that does not, does nothing instead of failing |

`EventPublication.NEVER` and `EventPublicationStrategy.PUBLISH_ONLY` do not store the change. A Model that is rebuilt
from its events refuses them.

## Edge cases

- **A deleted child and a rule about the result of its parent.** The parent cannot be found through a deleted child
  when the command has an `@AssertLegal(afterHandler = true)` that takes that parent. The command fails. Give the
  command the ID of the parent.
- **A command that is applied twice.** This happens when its handler has `@LocalHandler(logMessage = true)` or runs
  in another application. Set `automaticHandling = AutomaticModelHandling.DISABLED` on the `@Apply` of such a
  command.
- **Publishing in `@Apply`.** Publishing a message or metric makes the command fail with `FZ-SDK-0011`, and nothing
  is stored. With `TestFixture.createAsync()` the result is a technical error and the details are in the log.

## Do not

| Do not | Instead |
| --- | --- |
| Return a collection when the command changes one Order and one Coupon | One `@Apply` method for each |
| Put `@Apply` on the Model for a single command | `@Apply` in the command |
| Set `disableCompatibilityCheck` to overwrite a Model | A `@Nullable` Model parameter; the option does not overwrite |

## More

The Javadoc of `Apply` has the exact contract. Splitting a command and changing Models before `@Apply` is in
`/docs/sdk/manuals/intercept-apply`, reading children in `/docs/sdk/manuals/graph`.
