# Search collections in depth

`io.fluxzero.sdk.persisting.search.IndexOperation`, `io.fluxzero.sdk.persisting.search.BulkUpdateBuilder`,
`io.fluxzero.sdk.tracking.handling.HandleDocument`

## Purpose

This article has the less common ways to store, read and delete documents in a collection of your own. Start with
`/docs/sdk/manuals/documents`.

| Need | Use |
| --- | --- |
| Store and delete many documents together | `Fluxzero.bulkUpdate("release-notes")` |
| Delete the documents that a search finds | `delete()` at the end of the search |
| Let old documents disappear by themselves | `retention` in `@Searchable` |
| Find documents by a period | `timestampPath` and `endPath`, with `since`, `before` or `inPeriod` |
| Keep one field of a nested object in or out of the search | `@SearchExclude` and `@SearchInclude` |
| Store something with the document that is not in the class | `addMetadata` |

## Many documents at once

`Fluxzero.index(notes)` stores every element of a collection. To combine storing and deleting:

```java
Fluxzero.bulkUpdate("release-notes")
        .index(newNotes)
        .indexIfNotExists(defaultNote)
        .delete("build-41")
        .execute();
```

When one bulk update has the same ID more than once, only the last operation counts.

A search can end with `delete()`. It deletes every document that the search finds:

```java
public record RemoveReleaseNotes(@NotNull Instant before) {
}

public class ReleaseNoteCleanup {
    @HandleCommand
    void handle(RemoveReleaseNotes command) {
        Fluxzero.search(ReleaseNote.class).before(command.before()).delete();
    }
}
```

Several documents by their IDs: `Fluxzero.getDocuments(ids, ReleaseNote.class)`. A document that does not exist is
left out, and the order is not the order of the IDs.

## Documents that disappear by themselves

```java
@Searchable(collection = "import-log", timestampPath = "importedAt", retention = "P90D")
public record ImportLogEntry(@EntityId String importId, String text, Instant importedAt) {
}
```

A document is removed some time after its end time is more than 90 days ago. Without an `endPath` the end is the same
as the start; a document without a time is kept. The setting belongs to the collection: classes that share a collection
give the same value. Removing `retention` from the class does not switch it off; `retention = "-"` does. It needs
Fluxzero Runtime 2.21.0 or later.

```java
fixture.givenCommands("/imports/import-prices.json")
        .givenElapsedTime(Duration.ofDays(100))
        .whenQuery(new GetImportLog())
        .expectResult(List.of());
```

## A period

```java
@Searchable(collection = "offers", timestampPath = "from", endPath = "until")
public record Offer(@EntityId String offerId, Instant from, Instant until) {
}
```

| Search | Finds the offers that |
| --- | --- |
| `since(t)` | End at `t` or later |
| `before(t)` | Start before `t` |
| `inPeriod(a, b)` | Overlap the period from `a` to `b` |

An offer without `until` has no end, so every `since` finds it. A document without any time matches all three.

## Fields in and out of the search

`@SearchExclude` keeps a field in the document but out of the search. On a field with a nested object it takes out
everything below it. To keep one field findable, put `@SearchExclude` on the nested class and `@SearchInclude` on
that field:

```java
@SearchExclude
public record Reviewer(@SearchInclude String name, String email) {
}
```

A search for the name finds the document, a search for the email address does not.

## Metadata on a document

```java
Fluxzero.prepareIndex(note).addMetadata("source", "erp").index();

List<ReleaseNote> imported = Fluxzero.search(ReleaseNote.class).matchMetadata("source", "erp").fetchAll();
```

A `@HandleDocument` method gets it as a `Metadata` parameter. Storing the document again without metadata removes it.
Prefer a field in the class; metadata is for what the class cannot have.

## What a document handler gets

- **Only the latest version is certain.** A handler skips versions of a document that were replaced before it read
  them. For work that must see every change, handle the event that led to it.
- **A deletion is not seen.** The method is not called for a document that is deleted.
- **A returned document is stored only when its `@Revision` is higher** than that of the stored one. This is meant for
  a new shape of the class; see `/docs/sdk/guides/migrate-document-collection`. With the same revision nothing changes.
- **Returning `null` deletes the document**, when the return type of the method is the type of the document. A `void`
  method changes nothing.

## Do not

| Do not | Instead |
| --- | --- |
| Fetch all documents and delete them one by one | A search with `delete()` |
| Depend on the order of operations on one ID in a bulk update | One operation per ID |
| Change the content of a document by returning it from `@HandleDocument` | `Fluxzero.index` in the handler that knows the change |
| Use `retention` for a list that must be exact | A condition such as `since` in the query as well |

## More

The Javadoc of `IndexOperation`, `BulkUpdateBuilder` and `Searchable` lists every option. Moving documents is in
`/docs/sdk/guides/migrate-document-collection`, maintenance on a running application in
`/docs/sdk/operations/search-maintenance`, and searching in `/docs/sdk/deep-dives/search`. For the rare case that needs
a plain value by key there is a key-value store, `Fluxzero.keyValueStore()`.
