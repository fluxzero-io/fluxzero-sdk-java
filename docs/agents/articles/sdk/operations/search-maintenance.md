`DocumentStore` and `Search` expose namespaced document maintenance without database access. Use these operations for
application-owned projections, read models, and audit collections. They do not delete the Model events or other
sources from which a projection may later be rebuilt.

## Targeted document operations

```java
DocumentStore documents = Fluxzero.get().documentStore();

documents.deleteDocument(documentId, "projection-v3").join();
documents.moveDocument(documentId, "projection-v2", "projection-v3").join();
```

The default overloads use `Guarantee.DEFAULT` (`STORED` in SDK 2.x unless explicitly overridden). Keep the returned future in the operation result and verify absence or
the target collection afterward. A move changes the collection of the indexed document; handlers following a document
collection log must be reviewed for the move.

For query-selected maintenance, build the same indexed constraints used for a read and finish with `delete()` or
`move(targetCollection)`:

```java
Fluxzero.search("projection-v2")
        .match("OBSOLETE", true, "status")
        .delete()
        .join();
```

Before executing, run the same constrained search as a count and bounded result preview. Do not replace a precise indexed
predicate with `fetchAll()` plus Java filtering.

## Bulk updates

Use one collection-scoped builder when mixed index and delete operations belong in one stored request:

```java
Fluxzero.bulkUpdate("projection-v3")
        .index(currentDocument)
        .delete(obsoleteDocumentId)
        .executeAndWait();
```

`indexIfNotExists(...)` prevents replacement of an existing ID. `execute()` returns a future with
`Guarantee.STORED`; `executeAndForget()` uses `Guarantee.DEFAULT` and is a poor choice for operator tooling
that must report a verified outcome. Treat each collection/document-ID pair as one final update in the batch: do not
depend on repeated operations for the same ID being executed sequentially, and do not claim that a multi-document bulk
request is an application transaction.

When operations are prepared independently, `Fluxzero.prepareIndex(value).toBulkUpdate()` produces a public
`BulkUpdate` value and `DocumentStore.bulkUpdate(updates)` stores the collected batch. This does not turn an index
operation into a deletion merely by changing its ID; use an explicit delete update or the collection-scoped builder
for mixed index/delete work.

## Collection deletion and audit trails

`Fluxzero.deleteCollection(collection)` or `DocumentStore.deleteCollection(collection)` permanently deletes every
document in that collection. Require explicit approval naming the namespace and resolved collection. First record a
count and result preview, and identify whether a replay can rebuild the collection. After deletion, verify both the collection and
any dependent public query or socket snapshot.

`DocumentStore.createAuditTrail(collection, retentionTime)` configures a collection as a searchable audit trail whose
history is pruned according to its retention. With a null retention, the value that this instance has already set in
code applies, or otherwise the one in a property or annotation; without any, history is kept indefinitely. Treat audit
retention as a data-governance decision and do not copy a platform default into application assumptions.

Deleting a search collection is not complete domain-data deletion. To remove a persisted Model including its
events, snapshot, relationships, and searchable representation, use Model deletion instead.

## Collection retention

An ordinary, mutable collection keeps its documents until they are deleted. Set a retention time to let the Runtime
remove old documents, also while the application is offline:

```java
@Searchable(collection = "minutes", timestampPath = "start", endPath = "end", retention = "P7D")
record MinuteWindow(@EntityId String id, Instant start, Instant end) {
}

// In code, for example when the same type is written to several collections. Call this at startup.
documents.setRetentionTime("hours", Duration.ofDays(90)).join();
documents.forNamespace("archive").setRetentionTime("hours", Duration.ofDays(400)).join();
```

Rules for every collection:

- The Runtime stores one value per namespace and collection. The last value set wins, so applications and types that
  share a collection must configure the same value. If they store different Models in it, only documents of the Models
  that the last sender knew when it sent the value are removed.
- On an audit trail, `setRetentionTime` replaces the retention passed to `createAuditTrail`. Its partitions are removed
  by start timestamp, including documents without an end timestamp.
- Other documents are removed periodically once their end timestamp is older than the retention time. Without an
  `endPath` the end equals the start timestamp. Documents without an end timestamp are kept, so set a `timestampPath` or
  `endPath`, or pass timestamps when indexing. `DocumentStore` ignores these paths when a list of objects is indexed
  together with a collection name, or with `indexIfNotExists`.
- Reducing retention permanently deletes older documents. Increasing it later does not restore them; rebuild the
  collection from its source if that still exists.
- During a rolling deployment, an old instance may still send its old annotated value, which then stays in place. To
  extend or disable retention, change the annotation, and call `setRetentionTime` once all old instances have stopped.
- Each application instance sends one annotated value per collection and namespace: that of the first type written to
  its annotated collection (for a Model, the first commit or reindex), unless the instance already called
  `setRetentionTime` for it, or `createAuditTrail` with a retention. It does not apply when the type is written to
  another collection.
- Removing `retention` from the annotation leaves the stored value in place. Use `"-"`, or
  `setRetentionTime(collection, null)`, to disable retention.
- Deleting the collection also removes the value. The instance that deleted it sends an annotated value again on its
  next write. After an explicit `setRetentionTime`, call it again once the deletion has completed. Other running
  instances do not send their value again until they restart.
- `@Searchable(retention = ...)` is ignored for `@Stateful` types. `setRetentionTime` is not: it removes handler
  instances, including active ones. Without timestamp paths, that happens if they were not updated for that long.
- Do not set a retention time on the collection of a stored Graph projection. Its Graphs would be removed as well.
- The in-memory client and the test server remove expired documents when the retention time is set and on every write to
  the collection, so a document with an old timestamp disappears when it is written, before a stored Graph is made of
  it. Advancing the time alone does not remove anything. They treat an audit trail like any other collection.
- This requires Fluxzero Runtime 2.21.0 or later. On an older one `setRetentionTime` fails. An older test server does
  not answer it at all, so upgrade that together with the SDK. An annotated value then has no effect, but writes
  succeed.
- If the annotated value is invalid or could not be sent, an error is logged and it is not sent again until a restart. A
  Model with an invalid value is rejected instead, unless that value contains a property placeholder.

### Settings per collection in application properties

Retention and the storage type can also be configured per collection, for example to use another value per environment:

```properties
fluxzero.search.retention.minutes=P30D
fluxzero.search.storage.logins=auditTrail
fluxzero.search.retention.logins=P365D
```

- The application that writes to the collection reads these through `ApplicationProperties`, so all its sources, their
  precedence and encrypted values work. They apply in every namespace to which it writes.
- The retention property replaces the annotated value, but not a value that the instance has already set in code, with
  `setRetentionTime` or `createAuditTrail`. Each instance sends it once, on the first write of any type to the
  collection, including `@Stateful` types and Models. The other rules above apply to it as well. `"-"` disables
  retention. A blank value counts as not configured, but also hides values from sources with a lower precedence. If the
  property is invalid, an error is logged and the annotated value is not used either.
- The storage type is `regular` (default) or `auditTrail`. It only affects a collection that does not exist yet: an
  existing regular collection remains regular, and a warning is logged. The first operations are sent in their original
  order once the audit trail has been created, so await them before closing the application. Writes fail if that fails,
  and as long as the value is invalid. This needs Fluxzero Runtime 1.60 or later.
- Documents of Models, Aggregates and `@Stateful` handlers have to be updated, so they cannot be stored in an audit
  trail. If they are in the first write to a collection, or if a registered Model is stored in it, an error is logged
  and the collection becomes a regular one. Commits of Models ignore the storage property. Do not write them to an audit
  trail later either.
- Do not use `auditTrail` for a collection to which documents are moved: documents of a regular collection cannot be
  moved there. After deleting an audit trail, await the deletion and restart the other instances before writing to it
  again. That would otherwise create a regular collection. Awaiting is only sufficient with default guarantee `STORED`.
- Changed properties have effect after a restart. If they come from a watched file, they also have effect on collections
  to which the instance has not written yet.
- The property ends with the exact, case-sensitive collection name, whatever characters it contains. In a `.properties`
  file, escape spaces, `:`, `=` and `\` with a backslash and write all non-ASCII characters as `\uXXXX`:
  `fluxzero.search.retention.my\ items\:2026=P7D`. JSON configuration files only need the usual JSON escapes. In YAML,
  put `"-"` between quotes. The internal `$snapshots` collection ignores both properties.
- For a Model, use the name that `DocumentStore.determineCollection(Task.class)` returns. Without a configured
  collection that is `$modelGraphComponents/Task`, not `Task`.
- The conventional environment variable of `my-items` is `FLUXZERO_SEARCH_RETENTION_MY_ITEMS`. It also applies to
  collections such as `my_items`, `myItems` and `My Items`, and overrides other sources. With Spring Boot, a property
  for `myItems` in a file also applies to `my-items` and `myitems`, unless these have their own property in the same
  source. Names that consist of little more than punctuation can be confused even then. If an application has several of
  these, give each its own property in one file, with its exact name and `"-"` for no retention: retention permanently
  deletes documents.

### Retention of Models

A searchable, event-sourced Model can have retention too. Configure it with
`@Model(searchable = true, searchSettings = @SearchSettings(retention = "P90D"))` or
`setRetentionTime(Task.class, duration)`. Without timestamp paths, the period starts at the last change. Only the search
document is removed, not the Model:

- `loadModel` and `loadGraph` still return the Model. Searches do not, and it is also missing as a child from Graphs
  that `searchGraph` composes. `loadCurrentModelState` reads the document, so it fails.
- The Runtime keeps a document if it may no longer have all events of the Model. If the namespace had Models before
  Fluxzero Runtime 2.16, that applies to all documents in collections of Models until the Runtime has completed its
  backfill, which it only starts with `fluxzero.modelEventBackfill=true`.
- The document returns when the Model changes or after `graph.reindex()`. Restored documents that have already expired
  are removed again, so first disable or extend retention with an awaited `setRetentionTime`.
- A stored Graph projection remains searchable as long as nothing in it changes, but never becomes outdated: if the
  document of its root is missing when something in the Graph changes, or when the projection is rebuilt, that Graph is
  removed as well. It returns together with the document. An exception is a Model that was adopted by a migration and
  has not changed since: its Graph can be composed from a copy that retention does not remove. A child without a
  document is left out when a stored Graph is updated.
- A `@HandleDocument` method for a Graph does not receive a Model while its document is missing, also not when a child
  changes. It receives the current Graph after `graph.reindex()` or the next change of the Model itself. The Model is
  not reported as deleted, unless it really is. SDK versions before collection retention do report it as deleted, so
  first upgrade all applications with such handlers.

The document of any other Model holds its state, so it must not be removed:

- The Runtime only removes documents of event-sourced Models for which the retention time was set, and only if all
  events of the Model are stored. It keeps the others and logs a warning once. Models that ever changed without storing
  the event, for example when they only had `DOCUMENT` persistence, are therefore kept.
- Pass the type of the Model instead of its collection name, so that it is recognized before its handlers are
  registered. A later call that uses the collection name in an application that does not know the Model stops the
  removal of its documents.
- `setRetentionTime` and the annotation reject a collection that is known to hold the state of a Model with only
  `DOCUMENT` persistence.
- An Aggregate that is not event-sourced is only recognized when its type is passed. Never set a retention time using
  the name of its collection, and do not share that collection with a Model that has retention.
- Switch an event-sourced Model with retention to `DOCUMENT` only in two deployments. First deploy `"-"`. Once all old
  instances have stopped, call `setRetentionTime(Task.class, null).join()` and then reindex the Models without a
  document. Change the persistence in the next deployment. Otherwise the Runtime can remove documents that have become
  the state. Such a Model cannot be loaded until it is event-sourced and reindexed again; its events are kept.

## Activate collection-value semantics

Upgrade all Runtime nodes before setting `fluxzero.search.collectionValues=true` (`FLUXZERO_SEARCH_COLLECTION_VALUES`)
or defaults version `2026.10.09`. With older/absent defaults, the dedicated property can opt in; false always opts out.
The SDK adds a minimum beside the existing maximum only for distinct repeated values. The Runtime stores it in the
existing sortable JSON, with one extra minimum index per affected path; no values table or extra JSON column.
Reindex from typed application state through the normal document flow, for example `@HandleDocument`; the customer owns
scheduling, progress and retries. Resending old persisted maximum-only entries is insufficient. There is no Runtime
preparation, activation or backfill API. Include the actual Model source/Graph projection collections.

For an annotated collection/path without a minimum index, Runtime retains the original maximum SQL and behavior,
including explicit MIN. This also covers failed/incomplete minimum index creation. Once the index exists, it indexes
`coalesce(minimum, maximum)`, including old rows without minimum JSON. Queries across collections preserve each
collection's fallback in PostgreSQL.

Fallback is per document: missing minimum means use its existing maximum, including explicit `SearchValue.min`.
Partial reindexing immediately changes only rewritten rows. Old SDK writes replace the whole sortable JSON and remove
previous minima. Upgrade all Runtime readers before new SDK writes; the reserved `$metadata` minimum entries are not
business sortable fields. Annotated filtering, sorting and pagination stay in PostgreSQL. Unannotated paths retain their
existing Runtime evaluation route. Cursors retain last-hit keys but are not snapshots: reindexing or minimum-index repair may move rows across
page boundaries. Complete reindexing before paging when a stable result set is required.

Aliases and opaque sortable objects retain SDK-produced extrema without Runtime document decoding. Comparisons reuse
existing sortable numeric precision/range and text normalization. New requests use explicit protocol envelopes:
an old Runtime rejects them rather than ignoring unknown filters. Roll back query semantics using the false override.
