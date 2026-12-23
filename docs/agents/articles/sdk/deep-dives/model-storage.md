# How a Model is stored and found

`io.fluxzero.sdk.modeling.Model#persistence`, `io.fluxzero.sdk.modeling.ModelPersistence`,
`io.fluxzero.sdk.modeling.Model#eventPublication`, `io.fluxzero.sdk.modeling.SearchSettings`,
`io.fluxzero.sdk.modeling.Parent#propagateSearch`

## Purpose

By default a Model is stored as the list of commands that were applied to it, and it is found by its ID. That is
right for almost every Model, so leave these options alone unless a requirement names one. Read this article when a
Model must be stored another way, or when it is unclear which Models a search of an owner finds.

## Three ways to store a Model

| `persistence` | Loaded from | Events | Earlier states |
| --- | --- | --- | --- |
| `EVENT_SOURCED` (default) | Its events | Stored and published | `previous()` and `revisions()` work |
| `{EVENT_SOURCED, DOCUMENT}` | Its events; a document of the current state is kept as well | Stored and published | Work |
| `DOCUMENT` | Its document | Stored and published | Work |

```java
@Model(persistence = ModelPersistence.DOCUMENT)
public record ExchangeRate(@EntityId ExchangeRateId rateId, BigDecimal rate) {
}
```

With all three, an event handler gets every applied command and the earlier states stay available. The difference
is where the current state comes from. Choose `DOCUMENT` for a Model with very many changes of which only the
latest counts, such as a rate or a counter: loading it does not replay its history.

## A Model without events

```java
@Model(persistence = ModelPersistence.DOCUMENT, eventPublication = EventPublication.NEVER)
public record ExchangeRate(@EntityId ExchangeRateId rateId, BigDecimal rate) {
}
```

Now only the current state is stored. No event is stored or published, so no event handler runs for a change, and
`previous()` gives the current state instead of the one before. Use it only when nobody needs to know what changed.
The command itself still goes through the command log, so this does not keep a value out of the logs; for that see
`/docs/sdk/manuals/protected-data`.

## Other options

| Attribute | Use it to |
| --- | --- |
| `snapshotPeriod = 100` | Load a Model with a very long history faster: the state is stored every hundred events |
| `cached = false` | Switch off caching of the latest state |
| `publicationStrategy` | Store the events without publishing them, or the reverse; one command can do this on its `@Apply`, see `/docs/sdk/deep-dives/apply` |
| `conflictPolicy` | Choose what happens when two commands change the Model at the same moment; see `/docs/sdk/deep-dives/concurrent-commands` |
| `searchSettings` | Choose the collection, the time fields and whether children are part of the search |

## Which Models a search of an owner finds

`searchable = true` on an owner starts a search that takes in the Models below it. A child is part of it only when
its `@Parent` gives its place in the owner.

```java
@Model(searchable = true)
public record Order(@EntityId OrderId orderId, OrderDetails details) {
}

@Model
public record Shipment(@EntityId ShipmentId shipmentId, @Parent(pathInParent = "shipments") OrderId orderId,
                       String carrier) {
}
```

| The child has | `Fluxzero.search(Shipment.class)` | `Fluxzero.searchGraph(Order.class)` on a value of the child |
| --- | --- | --- |
| `@Parent(pathInParent = "shipments")` | Finds it | Finds the order |
| `@Parent` without `pathInParent` | Does not find it | Does not find the order |
| `@Parent(pathInParent = "shipments", propagateSearch = false)` | Does not find it | Does not find the order |
| An owner with `@SearchSettings(includeDescendants = false)` | Does not find it | Does not find the order |

- `propagateSearch = false` cuts off that child and everything below it.
- `includeDescendants = false` on the owner limits the search to the owner itself.
- A child that must be found on its own, whatever its owner does, gets `searchable = true` itself.

## Edge cases

- **Not searchable is not private.** `searchable = false` on a child does not keep it out of the search of a
  searchable owner; `propagateSearch = false` does. Neither is an access rule: who may see a Model is decided in the
  query, see `/docs/sdk/manuals/authorization`.
- **Snapshots only with events.** `snapshotPeriod` and `ignoreUnknownEvents` on a Model with only `DOCUMENT` stop the
  application at start, with a message that names the Model.
- **How many snapshots.** `maxSnapshotCount` says how many snapshots are kept, `1` by default; a negative number
  keeps all.
- **The stored name.** A Model is stored under `name`, by default the simple class name. Applications that share a
  namespace set `fluxzero.model.namePrefix`, for example `billing`, so `Invoice` is stored as `billingInvoice`. Do
  not change the name or the prefix once there is data, unless the data is migrated.
- **Changing `persistence` later.** A Model that has data needs a migration; see
  `/docs/sdk/models/migration-testing`.

## Do not

| Do not | Use instead |
| --- | --- |
| Choose `DOCUMENT` because the Model must be searched | `searchable = true`; storage and search are separate |
| Switch off events to hide a value | `@ProtectData`, see `/docs/sdk/manuals/protected-data` |
| Add `pathInParent` to every `@Parent` | Only where the owner is searched or returned with its children |
| Set `searchable = false` to hide a Model from other users | A filter on the sender in the query |

## More

The Javadoc of `Model`, `ModelPersistence`, `EventPublication`, `SearchSettings` and `Parent` has the exact
contract of each option, including caching, checkpoints and the commit policy. Searching is in
`/docs/sdk/manuals/search`, owners and children in `/docs/sdk/manuals/parent`, the Model itself in
`/docs/sdk/manuals/model`.
