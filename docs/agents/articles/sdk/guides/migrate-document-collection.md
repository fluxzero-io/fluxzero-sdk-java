# Migrate a document collection

This guide shows how to change documents that are already in the store. Use it when:

- a field of a document class is renamed, moved or gets another type;
- a field gets `@Facet` or `@Sortable` and the documents that are already stored must be found with it;
- documents must go to another collection.

A change of the class alone only counts for documents that are stored from then on. The steps below bring the
stored ones along. The example is a collection of release notes whose field `title` becomes `headline`.

The guide is about collections of the application's own; see `/docs/sdk/manuals/documents`.

## Give stored documents a new shape

### 1. Raise the revision and add an upcaster

```java
@Revision(1)
@Searchable(collection = "release-notes")
public record ReleaseNote(@EntityId BuildId buildId, String headline, Instant publishedAt) {
}

public class ReleaseNoteUpcaster {
    @Upcast(type = "com.example.shop.releases.ReleaseNote", revision = 0)
    ObjectNode fromRevision0(ObjectNode document) {
        document.set("headline", document.remove("title"));
        return document;
    }
}
```

A document that was stored with `title` is now read with `headline`. A search does not see this yet: the stored
document still has the old shape, so a search on `headline` does not find it and a search on `title` still does.

### 2. Store the documents again

```java
@Consumer(name = "release-notes-to-revision-1", minIndex = 0)
public class ReleaseNoteMigration {
    @HandleDocument
    ReleaseNote on(ReleaseNote note) {
        return note;
    }
}
```

The handler gets every stored document, already through the upcaster. The document it returns is stored in the
current revision, and from then on a search on `headline` finds it.

- `minIndex = 0` with a new consumer name lets the handler start at the first document; see
  `/docs/sdk/manuals/consumers`.
- A document that already has the current revision is not stored again. The handler therefore does nothing for
  new documents and can stay until the next clean-up.
- To let the consumer stop by itself, add `maxIndexExclusive` with the moment from which the application stored
  the new revision, for example `IndexUtils.indexFromTimestamp(...)` of the time the release went live. Every
  document after that already has the new shape. This is optional.

### A new `@Facet` or `@Sortable`

The steps are the same, without the upcaster: put the annotation on the field, raise `@Revision`, and add the
handler of step 2. Without a higher revision the handler does not store the documents again, and a search on the
facet keeps missing the old ones.

## Move documents to another collection

```java
public class ReleaseNoteArchiving {
    @HandleCommand
    void handle(ArchiveReleaseNotes command) {
        Fluxzero.search("release-notes").move("release-archive");
    }
}
```

When the handler is done, the documents are in `release-archive`. No `join()` is needed: the consumer of the
handler waits for the move before it counts the command as done.

- With conditions only the documents that match are moved:
  `Fluxzero.search("release-notes").match("ARCHIVED", "status").move("release-archive")`.
- One document by its ID:
  `Fluxzero.get().documentStore().moveDocument(buildId, "release-notes", "release-archive")`.
- A search by class looks in the collection that `@Searchable` names. When the whole collection gets another
  name, change `@Searchable` in the same release, or the application finds nothing after the move.
- A `@HandleDocument` handler of the target collection gets the moved documents, as if they were stored there.

## Test it

- **The upcaster:** `whenUpcasting(...)` with a JSON file of the old shape; see `/docs/sdk/manuals/versioning`.
- **A move:** through the queries of the application. The query that reads the target collection finds the
  document, and the query that reads the old collection does not.
- **A handler that stores documents again:** only the asynchronous fixture, `TestFixture.createAsync(...)`, gives
  a handler the documents that were stored before it was registered.

## See also

- `/docs/sdk/manuals/documents`: storing, finding and deleting documents.
- `/docs/sdk/manuals/versioning`: revisions and upcasters for every stored type.
- `/docs/sdk/operations/search-maintenance`: all maintenance operations.
