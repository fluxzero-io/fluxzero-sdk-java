# Search in depth

`io.fluxzero.sdk.persisting.search.Search`, `io.fluxzero.sdk.modeling.GraphProjection`

## Purpose

This article has the less common forms of a search. Start with `/docs/sdk/manuals/search`.

| Need | Use |
| --- | --- |
| A list that keeps the same order on every page | A second `sortBy` on the ID |
| A page with the total number of results | `count()` before `skip` and `fetch` |
| Counts for the filters next to a list | `facetStats()` |
| Totals per category | `groupBy("status").aggregate("total")` |
| Owners by what their children contain | `whereChild`, `whereDescendant` |
| Faster search of a root with many children | A stored Graph: `@GraphProjection` |

## How text is compared

The address of the order is `Café Road 5`:

| Search | Found |
| --- | --- |
| `match("cafe road 5", "details.address")` | Yes; capitals, accents and spaces around the value do not count |
| `match("cafe road 5", true, "details.address")` | No; `true` compares the exact text |
| `match("Café", "details.address")` | No; `match` compares the whole value |
| `lookAhead("road caf")` | Yes; every word must be the start of a word, in any order |
| `lookAhead("road caf", "customerName")` | No; it looks only in the fields that are named |

## Sort on more than one field

```java
Fluxzero.search(Order.class)
        .sortBy("total", true)
        .sortBy("orderId")
        .fetch(20, Order.class);
```

The first `sortBy` decides; the next one orders the results that are equal. End with the ID when results are shown in
pages, so that no order appears on two pages or on none. Each field needs `@Sortable`. Results without a value come
last; `sortBy("total", false, Search.NullOrder.FIRST)` puts them first.

## A page with the total

```java
public record OrderPage(List<Order> orders, long total) {
}

public record FindOrders(String term, @PositiveOrZero int page) implements Request<OrderPage> {
    @HandleQuery
    OrderPage handle() {
        Search<Order> search = Fluxzero.search(Order.class).lookAhead(term);
        long total = search.count();
        List<Order> orders = search.sortBy("total", true).sortBy("orderId").skip(page * 20).fetch(20);
        return new OrderPage(orders, total);
    }
}
```

## Counts and totals

`facetStats()` counts every value of every `@Facet` field, within the constraints of the search:

```java
List<FacetStats> stats = Fluxzero.search(Order.class).lookAhead(term).facetStats();
// [status=OPEN: 2, status=PAID: 1, tags=gift: 2]
```

Each `FacetStats` has a `name`, a `value` and a `count`. A list field, such as `tags`, counts each of its values.
`matchFacet("tags", List.of("gift", "fast"))` finds the orders with at least one of them.

```java
Map<Group, Map<String, FieldStats>> totals = Fluxzero.search(Order.class).groupBy("status").aggregate("total");
```

The key gives the category: `group.get("status")`. A `FieldStats` has `count`, `min`, `max`, `sum` and `average`. Use
`groupBy("status").count()` when only the number per category is needed.

A query can also return the future of `countAsync()`, `fetchAsync(...)` or `aggregateAsync(...)`; the handler then
does not wait.

## Search through relations

```java
Fluxzero.searchGraph(Order.class)
        .whereChild(Shipment.class, MatchConstraint.match("dhl", "carrier"), MatchConstraint.match(true, "sent"))
        .fetch(20);
```

This finds the orders with a shipment that is sent **and** goes with DHL. The result has all shipments of those
orders, not only the ones that match.

| Need | Use |
| --- | --- |
| Both conditions on the same child | Both in one `whereChild` |
| Each condition on any child | Two calls of `whereChild` |
| A condition on a Model further down | `whereDescendant(Parcel.class, constraint)` |
| The children of one owner | `Fluxzero.search(Shipment.class).whereParent(orderId)` |
| Everything of one type below an owner | `Fluxzero.search(Parcel.class).whereAncestor(orderId)` |
| Children by a value of their owner | `whereAncestor(Order.class, MatchConstraint.match("PAID", "status"))` |

`match("dhl", "shipments.carrier")` on `searchGraph` works too. Two of them can each match another shipment.

## Which children a search covers

A root with `searchable = true` takes the Models below it along when their `@Parent` has a `pathInParent`. They can
then also be searched by themselves.

| Need | Use |
| --- | --- |
| Keep one kind of child, and all below it, out of the search of its owner | `@Parent(pathInParent = "notes", propagateSearch = false)` |
| Keep all children out | `searchSettings = @SearchSettings(includeDescendants = false)` on the owner |

`searchable = false` on the child does not do this. A child that is kept out is also missing in the results of
`searchGraph`; it is still there with `Fluxzero.loadGraph`.

## Store the composed Graph

By default the root and its children are put together at the moment of the search. For a root that is searched often
or in large numbers, let Fluxzero store the result:

```java
@Model(searchable = true, graphProjection = @GraphProjection(mode = GraphProjectionMode.ASYNC))
public record Order(@EntityId OrderId orderId, UserId customerId, OrderDetails details, OrderStatus status) {
}
```

| Mode | The composed Graph | After a command |
| --- | --- | --- |
| `NONE`, the default | Not stored; composed at each search | A Graph search sees the change |
| `ASYNC` | Stored, updated after the change | A Graph search can be a moment behind |
| `AWAIT` | Stored | The result of the command waits for the stored Graph, so a Graph search sees the change |

Choose `ASYNC` for a root with many children or broad searches, and `AWAIT` when a screen searches right after a
command and must see the result. With `NONE`, a filter or a sort on a field first puts all candidates together, also
when `fetch` asks for only 20. A `whereChild` that leaves few roots avoids that.

## Edge cases

- **One findable field in a class that is excluded.** `@SearchExclude` on the class and `@SearchInclude` on the field.
- **Only some fields.** `includeOnly("details.address")` or `exclude("details")`, with
  `fetch(20, ObjectNode.class)`. This makes the answer smaller; it is not a protection of data.

## Do not

| Do not | Instead |
| --- | --- |
| Count by fetching everything | `count()`, `facetStats()` or `groupBy` |
| Two calls of `whereChild` for one child with both values | One `whereChild` with both constraints |
| Use `AWAIT` on every root | `NONE` until a search is slow |

## More

The Javadoc of `Search` lists every constraint and way to fetch. Documents that are not a Model are in
`/docs/sdk/manuals/documents`.
