# Graph<T>

`io.fluxzero.sdk.modeling.Graph`, `io.fluxzero.sdk.modeling.GraphProperty`

## Purpose

A `Graph<T>` is a Model together with the Models around it: its children, their children, and its owners. Use it
when a rule, a change or a query needs more than one Model that is found by an ID in the message.

A Model parameter is the standard. A method that needs the order takes an `Order`, and one that needs the owner of a
shipment takes the `Order` next to the `Shipment`. Take a `Graph<T>` only for what a Model parameter cannot give:
the children, a Model further down, or what the Model was before the change.

## The children in a rule or a change

```java
public record CancelOrder(@NotNull OrderId orderId) {
    @AssertLegal
    void assertNothingSent(Graph<Order> order) {
        if (order.childModels(Shipment.class).stream().anyMatch(Shipment::sent)) {
            throw OrderErrors.shipmentSent;
        }
    }

    @Apply
    Order apply(Order order) {
        return order.withStatus(OrderStatus.CANCELLED);
    }
}
```

The graph is found like a Model parameter: by the ID in the command that has the same name as the ID field of the
Model. Children are loaded when they are asked for. An `@Apply` method can take a graph too and return the changed
children; see `/docs/sdk/deep-dives/apply`.

## The Models around a Model in a query

```java
public record GetShipments(@NotNull OrderId orderId) implements Request<List<Shipment>> {
    @HandleQuery
    List<Shipment> handle() {
        return Fluxzero.loadGraph(orderId).childModels(Shipment.class);
    }
}
```

| Need | Use |
| --- | --- |
| The Model itself | `graph.get()`; `null` when it does not exist |
| The children of one type | `graph.childModels(Shipment.class)`; an empty list when there are none or the Model does not exist |
| Everything of one type below it, at any depth | `graph.descendantModels(Parcel.class)` |
| The owner | `graph.parentModel(Order.class)`, an `Optional` |
| An owner further up | `graph.ancestorModel(Order.class)`, an `Optional` |
| One Model below it by its ID | `graph.find(shipmentId, Shipment.class)`, an `Optional<Graph<Shipment>>`; empty when that Model belongs to another owner |

The methods without `Models` in the name (`children`, `descendants`, `parent`, `ancestor`) give graphs instead of
Models, to go on from there.

## The Model with its children as JSON

```java
public class OrderEndpoint {
    @HandleGet("/orders/{orderId}")
    Graph<Order> get(@PathParam OrderId orderId) {
        return Fluxzero.loadGraph(orderId);
    }
}
```

A graph that is returned from a query or a web handler becomes one JSON document: the Model with its children
nested under the `pathInParent` of their `@Parent`.

```json
{
  "orderId": "o1",
  "status": "AWAITING_PAYMENT",
  "shipments": [
    {"shipmentId": "s1", "orderId": "o1", "carrier": "dhl"}
  ]
}
```

A screen or API that shows an owner with its children needs no result type of its own for it. Children without a
`pathInParent` are not in the document; see `/docs/sdk/manuals/parent`. The generated API documentation describes
this document with `@ApiDocResponse(status = 200, modelGraph = Order.class)` on the endpoint; see
`/docs/sdk/web/api-discovery`.

## A field in that document that comes from another Model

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

A `@GraphProperty` method adds a field to the Model in the document: here every shipment gets an `address`. The
method takes the graph of its own Model or of an owner, so the value is kept in one place and not copied into the
child. The name of the field is the name of the method, or the value of the annotation.

## What changed, in an event handler

```java
public class OrderNotifier {
    @HandleEvent
    void handle(ChangeOrderDetails event, Graph<Order> order) {
        if (order.hasChanged(o -> o.details().address())) {
            Fluxzero.sendAndForgetCommand(new NotifyCustomer(
                    order.get().customerId(), "The address was " + order.previous().get().details().address()));
        }
    }
}
```

In a handler of an applied command the graph is the Model after that change. `hasChanged(selector)` says whether
that change touched a value, and `previous()` is the Model before it.

## Every change of a Model and the Models below it

```java
public class OrderProjector {
    @HandleEvent
    void handle(Graph<Order> order) {
        // called after every change of the order and of its shipments
    }
}
```

An `@HandleEvent` method whose only payload parameter is a `Graph<T>` is called for every change of that Model
and of the Models below it, whatever command made the change. Use it for what has to follow every change, such as
keeping a copy elsewhere up to date. `previous()` is the graph before the change; it is `null` when the change
created the Model. More is in `/docs/sdk/entities/graph-events`.

## Edge cases

- **A Model that does not exist.** An absent Model gives a Graph whose `get()` is `null`; absence itself does not fail
  the load.
- **Only what is reachable through `@Parent`.** A graph follows `@Parent` fields. A Model that only holds the ID of
  another Model, without `@Parent`, is not in its graph; load it by its own ID.
- **A `@GraphProperty` is only in the document of a graph.** It is computed when a `Graph<T>` becomes JSON, also
  in the results of `Fluxzero.searchGraph`. It is not stored: a Model that is returned without its graph does not
  have the field, and a search does not find its value.
- **Changing through a graph.** `graph.assertAndApply(command)` exists for a handler that owns a command, but
  `Fluxzero.assertAndApply(command)` does the same without loading anything first; see `/docs/sdk/manuals/apply`.

## Do not

| Do not | Use instead |
| --- | --- |
| Take a `Graph<T>` to read the Model or its owner | A parameter of the Model type |
| Call `Fluxzero.loadGraph` or `Fluxzero.loadModel` in `@Apply` or `@AssertLegal` | A Model or `Graph<T>` parameter |
| Keep the IDs of the children in the owner to find them | `childModels` on the graph |
| Write a result type that repeats an owner with its children | Return the graph |
| List every command of a Model in a handler to follow its changes | An `@HandleEvent` method with only a `Graph<T>` |
| Search the document store for the children of one owner | `childModels` on the graph; search is for lists over many owners |

## Types

```java
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.modeling.AssertLegal;
import io.fluxzero.sdk.modeling.Graph;
import io.fluxzero.sdk.modeling.GraphProperty;
import io.fluxzero.sdk.persisting.eventsourcing.Apply;
import io.fluxzero.sdk.tracking.handling.HandleEvent;
import io.fluxzero.sdk.tracking.handling.HandleQuery;
import io.fluxzero.sdk.tracking.handling.Request;
import io.fluxzero.sdk.web.ApiDocResponse;
import io.fluxzero.sdk.web.HandleGet;
import io.fluxzero.sdk.web.PathParam;
```

## More

The Javadoc of `Graph` lists every method, among them selecting part of a graph (`selectPaths`, `filterNodes`),
walking it (`stream`), and earlier states (`playBackToCondition`). Showing the history of a Model with `revisions`
is in `/docs/sdk/manuals/graph-history`. The limits of loading are in `Graph.Options`.
