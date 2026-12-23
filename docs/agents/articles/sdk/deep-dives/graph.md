# Graph<T> in depth

`io.fluxzero.sdk.modeling.Graph`, `io.fluxzero.sdk.modeling.GraphProperty`

## Purpose

This article has the less common forms of a graph. Start with `/docs/sdk/manuals/graph`.

| Need | Use |
| --- | --- |
| A field in the JSON of a graph that comes from another Model | `@GraphProperty` |
| A field in that JSON that comes from outside the graph | `withContext(...)` and `context(...)` |
| Return only a part of a graph | `selectPaths`, `filterNodes`, `filterBranches` |
| See what a move or a deletion did | A handler with only a `Graph<T>`, and `previous()` |
| The newest state in a handler of an older event | `graph.current()` |

## A field that comes from another Model

```java
@Model
public record Shipment(@EntityId ShipmentId shipmentId, @Parent(pathInParent = "shipments") OrderId orderId,
                       String carrier) {
    @GraphProperty
    String address(Graph<Order> order) {
        return order.get().details().address();
    }
}
```

A `@GraphProperty` method adds a field when a graph becomes JSON: here every shipment gets an `address`. The method
takes the graph of its own Model or of an owner. The value stays in one place and is not copied into the child. The
name of the field is the name of the method; `@GraphProperty("destination")` gives it another name.

The field is not stored. A Model that is returned without its graph does not have it, and a search does not find it.

**A value from outside the graph.** Look it up once in the query and give it to the graph:

```java
public record DeliveryTimes(Map<String, String> byCarrier) {
}

public record GetOrderWithDelivery(@NotNull OrderId orderId) implements Request<Graph<Order>> {
    @HandleQuery
    Graph<Order> handle() {
        DeliveryTimes times = Fluxzero.queryAndWait(new GetDeliveryTimes());
        return Fluxzero.loadGraph(orderId).withContext(times);
    }
}
```

Each shipment reads its own part of it:

```java
@GraphProperty
String expected(Graph<Shipment> shipment) {
    return shipment.context(DeliveryTimes.class).map(times -> times.byCarrier().get(carrier)).orElse(null);
}
```

This keeps the lookup out of the `@GraphProperty` method, which runs once for every shipment.

## Return a part of a graph

The examples start with an order that has shipments, and shipments that have parcels.

| Need | Use | Result |
| --- | --- | --- |
| Only some lists | `graph.selectPaths("shipments")` | The order and its shipments, without parcels and without other children |
| Leave out some Models | `graph.filterNodes(node -> !(node.get() instanceof Shipment s) \|\| s.sent())` | Everything except the shipments that are not sent |
| Only the branches that match | `graph.filterBranches(node -> node.get() instanceof Shipment s && s.sent())` | The order with its sent shipments and what is below them; other children are left out |

They change only what is returned. To hide data from a user, use `@FilterContent`; see
`/docs/sdk/manuals/filter-content`.

## What a handler of every change gets

An `@HandleEvent` method with only a `Graph<Order>` is called for every change of an order and of the Models below
it. It may also take the `Metadata` or the `Message`.

| Change | `graph` | `graph.previous()` |
| --- | --- | --- |
| The order is created | The new order | `null` |
| A shipment is added, changed or deleted | The order with its shipments after the change | The order with its shipments before it |
| A shipment moves to another order | Called twice: once for each order | Each order before the move |
| The order is deleted | `get()` is `null`, without children | The order with its shipments before the deletion |

**A deletion needs a `Graph<T>`.** A handler of a deleting command that takes the Model itself is not called, because
there is no Model any more:

```java
@HandleEvent
void handle(DeleteOrder event, Graph<Order> order) {
    Order deleted = order.previous().get();
    Fluxzero.sendAndForgetCommand(new NotifyCustomer(deleted.customerId(), "Your order was removed"));
}
```

## The moment that a graph shows

| Where the graph comes from | It shows |
| --- | --- |
| A parameter of an event handler | The state right after that event, also when the handler runs later |
| `graph.current()` in that handler | The state at this moment |
| `Fluxzero.loadGraph(id)` in a query | The state at the moment of loading |

A graph does not follow later changes. Children that are read later from the same graph still belong to the moment
of the graph; load it again to see a newer state.

Use `current()` in a handler that must not act on something that has changed since:

```java
@HandleEvent
void handle(ShipOrder event, Graph<Order> order) {
    if (order.current().get().status() != OrderStatus.CANCELLED) {
        Fluxzero.sendAndForgetCommand(new PrintLabel(event.shipmentId()));
    }
}
```

## Edge cases

- **Two lists of the same child type.** Name the list: `graph.childModels("incoming", Transfer.class)`.
- **`find` looks only inside the graph.** `graph.find(shipmentId, Shipment.class)` is empty for a shipment of
  another order.
- **Changing through a graph.** `graph.assertAndApply(command)` exists for a handler that owns a command, but
  `Fluxzero.assertAndApply(command)` does the same without loading anything first.

## Do not

| Do not | Instead |
| --- | --- |
| Call another system or run a query in a `@GraphProperty` method | `withContext` with one lookup |
| Hide data from a user with `selectPaths` or a filter | `@FilterContent` |
| Take the Model as parameter in a handler of its deletion | A `Graph<T>` and `previous()` |

## More

The Javadoc of `Graph` lists every method. Earlier states are in `/docs/sdk/manuals/graph-history`, and searching
graphs is in `/docs/sdk/deep-dives/search`.
