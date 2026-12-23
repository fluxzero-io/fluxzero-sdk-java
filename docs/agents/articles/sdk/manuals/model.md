# @Model

`io.fluxzero.sdk.modeling.Model`

## Purpose

A `@Model` is a piece of domain state that Fluxzero stores: an order, a shipment, a customer. It changes only
through `@Apply` methods, usually in commands. By default the payload of each applied command is stored as an event
and the Model is rebuilt from its events, so it has a history. Fluxzero loads, stores and caches it; the application
writes no repository and no save call.

Make one Model for each thing that is created, changed or deleted by itself. A shipment is its own Model, also when
it always belongs to an order.

A Model is passive: it holds state and rules, and does nothing by itself. Something that acts, by reacting to
messages and remembering what it needs for that, such as a payment process that waits for a payment, is a
`@Stateful` handler. A value that only exists as part of something else, such as an address, is a record without
`@Model`.

## A Model

A Model is an immutable record with one `@EntityId` field of its typed ID class. `@With` from Lombok gives the copy
methods that `@Apply` uses.

```java
@Model
@With
public record Order(@EntityId OrderId orderId, UserId customerId, OrderDetails details, OrderStatus status) {
}

@With
public record OrderDetails(@NotNull @Valid DeliveryAddress address, @NotBlank String contactEmail, String note) {
}

public record DeliveryAddress(@NotBlank String street, @NotBlank String city, @NotBlank String country) {
}
```

Put the descriptive data of a Model, which a user enters and edits, in one value such as `OrderDetails`. The Model
then has few fields: its ID, its owner, the details, and what the system keeps itself, such as a status. The
commands carry the same value, so the validation annotations are written once, on the fields of the value. Do this
also when the details have one field today. `OrderDetails` and `DeliveryAddress` are records without `@Model`.

## Change a Model

A command with an `@Apply` method creates, updates or deletes the Model. See `/docs/sdk/manuals/apply`.

```java
public record PlaceOrder(@NotNull OrderId orderId, @NotNull @Valid OrderDetails details) {
    @Apply
    Order apply(UserId customerId) {
        return new Order(orderId, customerId, details, OrderStatus.AWAITING_PAYMENT);
    }
}

public record ChangeDeliveryAddress(@NotNull OrderId orderId, @NotNull @Valid DeliveryAddress address) {
    @Apply
    Order apply(Order order) {
        return order.withDetails(order.details().withAddress(address));
    }
}
```

A command that replaces all details carries `OrderDetails`. A command that changes one part carries that part.

## Read a Model

| Where | How |
| --- | --- |
| In `@Apply`, `@AssertLegal` or a handler method | Take the Model as parameter |
| In a query, by ID | `Fluxzero.loadModel(orderId).get()`; `null` when it does not exist |
| With its children or its owners | `Fluxzero.loadGraph(orderId)`; see `/docs/sdk/manuals/parent` |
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
| `graphProjection` | On a root: store the Model with its children as one document, to keep Graph searches fast; see `/docs/sdk/manuals/search` |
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
  shape of a command needs `@Revision` and `@Upcast`; see `/docs/sdk/manuals/versioning`.
- **`persistence = ModelPersistence.DOCUMENT`.** The Model is then loaded from its stored document instead of from
  its events. The applied commands are still stored and published as events, so handlers, `previous()` and
  `revisions()` keep working. Only a Model that also switches off its events with `eventPublication` loses its
  earlier states.
- **Annotation processing.** Models are found through an index that is made when the code is compiled. An
  application from the starter app has this switched on.
- **A list inside a Model.** A list of values without identity of their own, such as tags, is a normal field. A list
  of things that are changed one by one is a Model per element with a `@Parent`.
- **`@Member`.** Existing code may keep such a list inside the owner, as `@Member List<OrderLine> lines`. It is
  supported, and not the way to write new state. A command that adds, changes or removes a member needs a handler
  that calls `Fluxzero.loadGraph(orderId).assertAndApply(command)`; whether such a command is handled without a
  handler depends on where its `@Apply` is declared.
- **`assertAndApply` after `Fluxzero.loadModel`.** It returns the new state and stores nothing. Only
  `Fluxzero.loadGraph(id).assertAndApply(command)` stores the change.

## Do not

| Do not | Instead |
| --- | --- |
| Put a collection of other Models in a Model | A `@Parent` field on the child |
| Make one large Model that contains everything of a domain | One Model for each thing with its own identity |
| Give the Model and its commands a separate field for every piece of descriptive data | One details value, such as `OrderDetails`, in the Model and in the commands |
| Write a class with setters | An immutable record; return a new value from `@Apply` |
| Load a Model, change it and store it in a handler | `@Apply` in the command |
| Write a repository, DAO or cache for Models | Nothing; Fluxzero stores and loads them |
| Use `@Aggregate` for new state | `@Model`; `@Aggregate` is legacy |
| Let a Model react to messages or keep the progress of a process | A `@Stateful` handler |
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
changes and rules, `/docs/sdk/manuals/parent` for Models that belong together. The storage options and what a
search of an owner finds are in `/docs/sdk/deep-dives/model-storage`; two commands at the same moment in
`/docs/sdk/deep-dives/concurrent-commands`. For one complete application, see `/docs/sdk/essentials/example-app`.
