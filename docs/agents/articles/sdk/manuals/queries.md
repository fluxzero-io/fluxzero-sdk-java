# Queries

`io.fluxzero.sdk.tracking.handling.HandleQuery`, `io.fluxzero.sdk.tracking.handling.Request`

## Purpose

A query asks for data and changes nothing. It is a record that says what is asked and what comes back, and it
answers itself. Everything that reads goes through a query: a screen, an API endpoint, another handler and a test.

## A query

```java
public record GetOrder(@NotNull OrderId orderId) implements Request<Order> {
    @HandleQuery
    Order handle() {
        return Fluxzero.loadModel(orderId).get();
    }
}
```

`Request<Order>` gives the type of the result to whoever sends the query. The `@HandleQuery` method inside the
record answers it; there is no handler class and nothing to register. Such a query is answered where it is sent,
in the same thread, and is not stored in the query log. A constraint that fails, such as the `@NotNull`
here, refuses the query with a `ValidationException` before the method runs. `null` is a valid answer: here it means
that the order does not exist.

## A list

```java
public record FindMyOrders(OrderStatus status, @Min(1) @Max(100) int limit) implements Request<List<Order>> {
    @HandleQuery
    List<Order> handle(UserId senderId) {
        var search = Fluxzero.search(Order.class).match(senderId, "customerId");
        if (status != null) {
            search = search.match(status, "status");
        }
        return search.fetch(limit, Order.class);
    }
}
```

A list over many Models comes from search, which needs `@Model(searchable = true)` on the Model. Always give a list
a limit. The sender comes in as a parameter and never as a field of the query, so nobody can ask for the orders of
someone else.

| Need | Use |
| --- | --- |
| One Model by its ID | `Fluxzero.loadModel(id).get()` |
| A Model with the Models around it | `Fluxzero.loadGraph(id)`; see `/docs/sdk/manuals/graph` |
| A list of Models by their values | `Fluxzero.search(Order.class).match(value, "field").fetch(limit, Order.class)` |
| A number of Models | `Fluxzero.search(Order.class).match(value, "field").count()` |
| The sender, the time, the metadata | A parameter: `UserId`, `Sender`, `Instant`, `Metadata` |
| Who may ask | The same annotations and rules as for a command; see `/docs/sdk/manuals/authorization` |

## Send a query

```java
Order order = Fluxzero.queryAndWait(new GetOrder(orderId));
```

The type of the result follows from `Request<Order>`. `Fluxzero.query(...)` gives a `CompletableFuture` instead of
waiting. The sender does not know where the query is answered, so it may be in another application.

## A query answered by a handler class

```java
public record GetShippingRate(@NotBlank String carrier) implements Request<Integer> {
}

public class ShippingRates {
    @HandleQuery
    Integer handle(GetShippingRate query) {
        return rates.get(query.carrier());
    }
}
```

Use a handler class when the answer needs something that a record cannot hold, such as a client or a cache, or when
another application answers the query.

A handler class is not local. The query is stored in the query log, a consumer of the application that has the
handler picks it up, and the result goes back through the result log. That costs a round trip, and it is what lets
another application answer.

## Edge cases

- **A handler class that answers where the query is sent.** Put `@LocalHandler` on the class or on the method. The
  query is then answered in the thread of the sender and is not stored, as for a query that answers itself. Use it
  for a query that is asked often and answered from what the application already holds.
- **Nothing found.** Decide per query whether `null` or an error is the answer. For an error, throw one that the
  API of the feature names, as for a rule.
- **A query does not change anything.** It applies no command and sends none that changes a Model. A read that has
  to record something is a command with a result.
- **The result is what leaves the application.** A Model returned from a query is serialized as it is. Fields that
  not every sender may see need their own protection; see `/docs/sdk/manuals/filter-content`.

## Do not

| Do not | Use instead |
| --- | --- |
| Put the sender's user ID in the query | A `UserId` or `Sender` parameter |
| Return a list without a limit | A `limit` field with `@Min` and `@Max` |
| Load every Model and filter in memory | `match` and the other constraints of search |
| Call `Fluxzero.loadModel` from a web endpoint or another handler | Send the query |
| Leave out `Request<T>` | Implement it; without it the sender gets an untyped result |

## Types

```java
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.tracking.handling.HandleQuery;
import io.fluxzero.sdk.tracking.handling.LocalHandler;
import io.fluxzero.sdk.tracking.handling.Request;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
```

## More

Sorting, paging, facets and the other constraints of search are in `/docs/sdk/manuals/search`. The Javadoc of
`HandleQuery` and `HandleMessage` lists the options of the annotation, and `/docs/sdk/manuals/test-fixture` shows
how a query is tested.
