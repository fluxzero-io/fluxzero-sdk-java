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
history is pruned according to its retention. A null retention delegates retention choice to the runtime. Treat audit
retention as a data-governance decision and do not copy a platform default into application assumptions.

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

- The Runtime stores one value per namespace and collection. The last value set wins, so applications that share a
  collection must configure the same value.
- Deleting the collection also removes the value. The instance that deleted it sends an annotated value again on its next
  write. After an explicit `setRetentionTime`, call it again once the deletion has completed. Other running instances do
  not send their value again until they restart.
- The annotated value is sent once per application instance, on the first write of that type to its annotated
  collection, unless that instance already called `setRetentionTime` for it. It does not apply when the type is written
  to another collection.
- Removing `retention` from the annotation leaves the stored value in place. Use `"-"`, or
  `setRetentionTime(collection, null)`, to disable retention.
- Documents are removed periodically once their end timestamp is older than the retention time. Without an `endPath`
  the end equals the start timestamp. Documents without an end timestamp are kept, so set a `timestampPath` or
  `endPath`, or pass timestamps when indexing.
- Reducing retention permanently deletes older documents. Increasing it later does not restore them; rebuild the
  collection from its source if that still exists.
- For an event-sourced Model, only its search document is removed. `loadModel` and `loadGraph` still return the
  Model, but searches do not: it is also missing as a child from Graphs that `searchGraph` composes.
  `loadCurrentModelState` reads the document, so it fails as well. The document
  returns when the Model changes or after `graph.reindex()`. Disable or extend retention before restoring documents that
  have already expired, as they are removed again otherwise. Configure it with
  `@Model(searchable = true, searchSettings = @SearchSettings(retention = "P90D"))` or with
  `setRetentionTime(Task.class, duration)`. Without timestamp paths, the period starts at the last change.
- Stored Graph projections are kept. While the document of a root is missing, its stored Graph is not updated. A child
  without a document is left out when a stored Graph is updated.
- A `@HandleDocument` method for a Graph does not receive a Model while its document is missing, also not when a child
  changes. It receives the current Graph after `graph.reindex()` or the next change of the Model itself. The Model is not
  reported as deleted, unless it really is.
- Do not set a retention time on the collection of a stored Graph projection. Its Graphs would be removed as well.
- The documents of a Model with only `DOCUMENT` persistence are its state. A retention time for its collection is
  rejected if the application knows the Model. Otherwise the Runtime protects them: it only removes documents of Models
  if the retention time was set for an event-sourced Model and their complete event history is stored. If not, it skips
  the collection and logs a warning. Pass the type of an event-sourced Model instead of its collection name, so that it
  is also recognized before its handlers are registered.
- Do not share the collection of an event-sourced Model with retention with other Models that are not event-sourced.
- An Aggregate that is not event-sourced is only rejected when its type is passed. Its documents are its state too, so
  never set a retention time using the name of its collection.
- Before switching an event-sourced Model to `DOCUMENT` only, disable retention with `"-"` or
  `setRetentionTime(Task.class, null)`, and reindex Models whose document has been removed. Removing the annotation is
  not enough. When switching the other way, migrate the existing Models before configuring retention.
- `@Searchable(retention = ...)` is ignored for `@Stateful` types. `setRetentionTime` is not: it removes handler
  instances, including active ones. Without timestamp paths, that happens if they were not updated for that long.
- This requires Fluxzero Runtime 2.21.0 or later. On an older one `setRetentionTime` fails; an annotated value is logged
  as an error and does not affect writes. An annotated value that could not be sent is not sent again until a restart.

Deleting a search collection is not complete domain-data deletion. To remove a persisted Model including its
events, snapshot, relationships, and searchable representation, use Model deletion instead.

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
