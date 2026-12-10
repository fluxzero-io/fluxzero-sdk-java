# Search

`io.fluxzero.sdk.persisting.search.Search`

## Purpose

Search finds Models and stateful handlers by their content: by text, by a field, by a range, sorted and in pages.
Loading by ID gives one Model; search gives the list. A search is written inside a query, and all filtering,
sorting and counting is done by the search, not in Java afterwards.

## Make a Model findable

```java
@Model(searchable = true)
@With
public record Order(@EntityId OrderId orderId, UserId customerId, OrderDetails details,
                    @Facet OrderStatus status, @Sortable int total) {
}
```

`searchable = true` stores the Model as a document after every change. A stateful handler is always searchable.

## A search in a query

```java
public record FindOrders(String term, OrderStatus status, Integer page) implements Request<List<Order>> {
    @HandleQuery
    List<Order> handle(UserId senderId) {
        return Fluxzero.search(Order.class)
                .match(senderId, "customerId")
                .lookAhead(term)
                .matchFacet("status", status)
                .sortBy("total", true)
                .skip((page == null ? 0 : page) * 20)
                .fetch(20, Order.class);
    }
}
```

A constraint with a `null` value is left out, so optional filters need no `if`.

| Need | Use |
| --- | --- |
| A field with exactly this value | `match(value, "status")`; a nested field as `"details.address"` |
| What the user types in a search box | `lookAhead(term)`: finds words that start with the term, in any field |
| Whole words in the text | `query(phrase)` |
| A category | `@Facet` on the field and `matchFacet("status", value)` |
| A range of a number | `@Sortable` on the field and `atLeast(min, "total")`, `below(max, "total")`, `between(min, max, "total")` |
| A period | `since(instant)`, `before(instant)`, `inLast(Duration.ofDays(7))`; they go by the time the Model was stored |
| Either of several | `any(constraints)`; the opposite with `not(constraint)` |
| Sorted | `@Sortable` on the field and `sortBy("total")`, or `sortBy("total", true)` for descending |
| A page | `skip(n)` and `fetch(size, Order.class)` |
| Only the first | `fetchFirstOrNull()` |
| How many | `count()` |
| How many per category | `@Facet` on the field and `facetStats()` |
| Statistics of a number | `aggregate("total")` |
| Children of a parent | `whereParent(orderId)` on the search of the child Model, which is searchable itself |

Always give `fetch` a maximum.

## Edge cases

- **`match` is exact.** `match("Station", "details.address")` does not find `Station Road 5`. For part of a text
  use `lookAhead` or `query`.
- **A search right after a change.** The result of a command that changes a Model comes back after the change
  is stored. A search of that Model that follows `Fluxzero.sendCommandAndWait` therefore sees the change. A view in
  a stateful handler follows the event and can be a moment behind.
- **Search in a rule.** A rule that must hold, such as a unique name, is not decided by a search. Give the thing
  that must be unique its own Model and ID; see `/docs/sdk/manuals/ids`.
- **A large Model with many children.** Searching roots by the content of their children is in
  `/docs/sdk/entities/graph-search`.

## Do not

| Do not | Use instead |
| --- | --- |
| Fetch everything and filter, sort or count in Java | The constraints, `sortBy` and `count` of the search |
| Search inside `@Apply` | Pass the value in the command, or take a Model as parameter |
| Search to load one Model by its ID | A Model parameter or `Fluxzero.loadModel(id)` |
| Leave out the sender in a search for a user's own data | `match(senderId, "customerId")` |
| `fetchAll()` for a list on a screen | `skip` and `fetch` with a page size |
| Build a second copy of a Model only to search it | `@Model(searchable = true)` |

## Types

```java
import io.fluxzero.common.search.Facet;
import io.fluxzero.common.search.Sortable;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.persisting.search.Search;
```

## More

The Javadoc of `Search` lists every constraint and way to fetch. Sorting is in `/docs/sdk/search/sorting`, facets
in `/docs/sdk/search/facets`, a worked list with count in `/docs/recipes/search-list-count`, and views in
`/docs/sdk/manuals/stateful`.
