# Earlier states of a Model

`io.fluxzero.sdk.modeling.Graph#previous`, `io.fluxzero.sdk.modeling.Graph#revisions`,
`io.fluxzero.sdk.Fluxzero#loadGraphAt`

## Purpose

A Model keeps its earlier states. An event handler uses them to see what a change did, and a query to show a
history, without a separate history Model or a list of changes.

## The state before a change, in an event handler

```java
public class PriceWatcher {
    @HandleEvent
    void handle(ChangePrice event, Graph<Product> product) {
        if (product.hasChanged(Product::price)) {
            Fluxzero.sendAndForgetCommand(new NotifySubscribers(event.productId(),
                    product.previousValue(Product::price), product.get().price()));
        }
    }
}
```

The `Graph<Product>` parameter is the product right after this event, also when the handler runs later and the
product has changed again. `previous()` is the product before the event, and `previousValue` one value of it. This
is the usual way to look back. Following every change of a Model and the Models below it is in
`/docs/sdk/manuals/graph`.

## A history in a query

```java
public record GetPriceHistory(@NotNull ProductId productId) implements Request<List<PriceChange>> {
    @HandleQuery
    List<PriceChange> handle() {
        return Fluxzero.loadGraph(productId).revisions()
                .filter(revision -> revision.hasChanged(Product::price))
                .limit(20)
                .map(revision -> new PriceChange(revision.map(Product::price).orElse(null), revision.timestamp()))
                .toList();
    }
}
```

`revisions()` gives the states of the product, newest first, back to its creation. `hasChanged` keeps only the
states in which the price changed, and `timestamp()` is the moment of that change. A rename that leaves the price
alone is left out.

| Need | Use |
| --- | --- |
| The state before the last change | `graph.previous()`, or `null` at the creation |
| One value of the state before | `graph.previousValue(Product::price)` |
| The state at a moment that was saved | `Fluxzero.loadGraphAt(productId, stateIndex)` |
| A moment to save for later | `graph.revisionStateIndex()` of the state you want to return to |
| The present state from an old one | `graph.current()` |
| Whether the last change touched a value | `graph.hasChanged(Product::price)` |

## Edge cases

- **The creation counts as a change.** The value is compared with `null`, so `hasChanged` is true for every
  property that has a value in the first state and false for one that is `null`. `previous()` and `previousValue`
  are `null` there.
- **A deletion is a state too.** Its value is `null`, and `hasChanged` is true for every property that had a
  value. Keep or skip it on purpose; in the history above it gives a price of `null`.
- **Save `revisionStateIndex()`, not `stateIndex()`.** `revisionStateIndex()` is the moment this state began.
  `stateIndex()` is the moment the whole Graph is read at. In an event handler it is the moment of the event, for
  a `Graph<T>` parameter and for `Fluxzero.loadGraph(...)` alike. Anywhere else it is `-1` after
  `Fluxzero.loadGraph(...)` until the Graph has read a value.
- **Filter before `limit`.** The filter may walk through more states than it returns, so always limit the result.
  For a long history on a busy screen, keep a searchable view instead.
- **The Models below are not in it.** `revisions()` of a root shows the changes of the root itself. Follow changes
  to its children with a `Graph<T>` event handler; see `/docs/sdk/manuals/graph`.

## Do not

| Do not | Use instead |
| --- | --- |
| Keep a list of earlier values in the Model | `revisions()` |
| Make a separate Model or event handler only to remember the history | `revisions()` in a query |
| Decide on the present from an old state | `current()`, or the injected Model in `@AssertLegal` |

## Types

```java
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.modeling.Graph;
import io.fluxzero.sdk.tracking.handling.HandleEvent;
import io.fluxzero.sdk.tracking.handling.HandleQuery;
import io.fluxzero.sdk.tracking.handling.Request;
import jakarta.validation.constraints.NotNull;
import java.util.List;
```

## More

Moving through the history by event or condition, read boundaries and strict reads are in
`/docs/sdk/models/temporal-graphs`.
