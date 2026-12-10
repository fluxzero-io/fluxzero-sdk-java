# @Model

`io.fluxzero.sdk.modeling.Model`

## Purpose

A `@Model` is a piece of domain state that Fluxzero stores: an order, a shipment, a customer. Commands change it and
every change is kept as an event, so the Model has a history. Fluxzero loads, stores and caches it; the application
writes no repository and no save call.

Make one Model for each thing that is created, changed or deleted by itself. A shipment is its own Model, also when
it always belongs to an order. It is not for a value that only exists as part of something else, such as an address
(a plain record), and not for the progress of a process (a `@Stateful` handler).

## A Model

A Model is an immutable record with one `@EntityId` field of its typed ID class. `@With` from Lombok gives the copy
methods that `@Apply` uses.

```java
@Model
@With
public record Order(@EntityId OrderId orderId, UserId customerId, BigDecimal amount, OrderStatus status,
                    DeliveryAddress address) {
}

public record DeliveryAddress(String street, String city, String country) {
}
```

A value such as `DeliveryAddress` is a plain record without annotations.

## Change a Model

A command with an `@Apply` method creates, updates or deletes the Model. See `/docs/sdk/manuals/apply`.

```java
public record PlaceOrder(@NotNull OrderId orderId, @NotNull BigDecimal amount, @NotNull @Valid DeliveryAddress address) {
    @Apply
    Order apply(UserId customerId) {
        return new Order(orderId, customerId, amount, OrderStatus.AWAITING_PAYMENT, address);
    }
}
```

## Read a Model

| Where | How |
| --- | --- |
| In `@Apply`, `@AssertLegal` or a handler method | Take the Model as parameter |
| In a query, by ID | `Fluxzero.loadModel(orderId).get()`; `null` when it does not exist |
| With its children | `Fluxzero.loadGraph(orderId)`; see `/docs/sdk/manuals/parent` |
| By anything else than its ID | `@Model(searchable = true)` and `Fluxzero.search(Order.class)` |

```java
public record GetOrder(@NotNull OrderId orderId) implements Request<Order> {
    @HandleQuery
    Order handle() {
        return Fluxzero.loadModel(orderId).get();
    }
}
```

```java
@Model(searchable = true)
public record Order(...) { }

public record FindOrders(OrderStatus status) implements Request<List<Order>> {
    @HandleQuery
    List<Order> handle() {
        return Fluxzero.search(Order.class).match(status, "status").fetch(100, Order.class);
    }
}
```

## Models that belong together

A Model that belongs to another gets a `@Parent` field with the ID of its owner. The owner has no list of its
children. See `/docs/sdk/manuals/parent`.

```java
@Model
public record Shipment(@EntityId ShipmentId shipmentId, @Parent OrderId orderId, String carrier) {
}
```

## Options

Leave these at their defaults unless a requirement names them.

| Attribute | Use it to |
| --- | --- |
| `searchable` | Make the Model findable with `Fluxzero.search` |
| `searchSettings` | Choose the collection, the time fields and whether children are part of the search |
| `graphProjection` | Store the Model with its children as one document, to keep searches on both fast |
| `name` | Keep the stored name when the class is renamed; the default is the simple class name |
| `persistence` | Store the current state as a document, besides or instead of the events |
| `snapshotPeriod` | Take a snapshot every so many events, when a Model has a very long history |
| `conflictPolicy` | Choose what happens when two commands change the Model at the same moment |
| `eventPublication`, `publicationStrategy` | Change whether and how applied commands are published as events |
| `cached` | Switch off caching of the latest state |

## Edge cases

- **The name is stored.** A Model is stored under the simple name of its class. Two Models with the same simple name
  in one application clash. When a class is renamed, set `name` to the old name.
- **History.** The Model is rebuilt from its events, and its events are the commands that were applied. An older
  shape of a command needs `@Revision` and `@Upcast`; see `/docs/sdk/serialization`.
- **Annotation processing.** Models are found through an index that is made when the code is compiled. An
  application from the starter app has this switched on.
- **A list inside a Model.** A list of values without identity of their own, such as tags, is a normal field. A list
  of things that are changed one by one is a Model per element with a `@Parent`.

## Do not

| Do not | Instead |
| --- | --- |
| Put a collection of other Models in a Model | A `@Parent` field on the child |
| Make one large Model that contains everything of a domain | One Model for each thing with its own identity |
| Write a class with setters | An immutable record; return a new value from `@Apply` |
| Load a Model, change it and store it in a handler | `@Apply` in the command |
| Write a repository, DAO or cache for Models | Nothing; Fluxzero stores and loads them |
| Use `@Aggregate` for new state | `@Model`; `@Aggregate` is legacy |
| Store the progress of a process in a Model | A `@Stateful` handler |
| Check the stored state of a Model in a test | Expect the events, or the result of a query |

## Types

```java
import io.fluxzero.sdk.modeling.Model;
import io.fluxzero.sdk.modeling.EntityId;
import io.fluxzero.sdk.modeling.Parent;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.tracking.handling.HandleQuery;
import io.fluxzero.sdk.tracking.handling.Request;
import lombok.With;
```

## More

The Javadoc of `io.fluxzero.sdk.modeling.Model` has the exact contract of each option. Related manuals:
`/docs/sdk/manuals/ids` for the typed ID, `/docs/sdk/manuals/apply` and `/docs/sdk/manuals/assert-legal` for
changes and rules, `/docs/sdk/manuals/parent` for Models that belong together. For one complete application, see
`/docs/sdk/essentials/example-app`.
