# Migrate a document collection

Two changes need more than a change of the class: stored documents that get a new shape, and documents that go to
another collection. This is about collections of the application's own; see `/docs/sdk/manuals/documents`.

## 1. A new shape: revision and upcaster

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

A document that was stored with `title` is now read with `headline`. That is enough for code that reads one
document. It is not enough for a search: the stored document still has the old shape, so a search on `headline`
does not find it, and a search on `title` still does.

## 2. Store the documents again in the new shape

```java
@Consumer(name = "release-notes-to-revision-1", minIndex = 0)
public class ReleaseNoteMigration {
    @HandleDocument
    ReleaseNote on(ReleaseNote note) {
        return note;
    }
}
```

- The method gets every stored document, already through the upcaster, and the document it returns is stored
  in the current revision. After that a search on `headline` finds it.
- A document that already has the current revision is not stored again, so the handler does not go round in
  circles and may stay in the application.
- `minIndex = 0` with a new consumer name makes the handler start at the first document; see
  `/docs/sdk/manuals/consumers`.

## 3. Another collection

```java
Fluxzero.search("release-notes").move("release-archive").join();
```

- With conditions only the documents that match are moved: `Fluxzero.search("release-notes")
  .match("ARCHIVED", "status").move("release-archive")`. One document by its ID:
  `Fluxzero.get().documentStore().moveDocument(buildId, "release-notes", "release-archive")`.
- A search by class looks in the collection that `@Searchable` names. When the whole collection gets another
  name, change `@Searchable` in the same release, or the application finds nothing after the move.
- A `@HandleDocument` handler of the target collection gets the moved documents, as if they were stored there.
- Run the move once, in a command handler that an operator calls. Count first with the same conditions, and
  check both collections afterwards.

## Tests

Test the upcaster on its own with a JSON file of the old shape: `whenUpcasting(...)`, see
`/docs/sdk/manuals/versioning`. A move is tested through the queries of the application: one that reads the
target collection finds the document, one that reads the old collection does not.

A handler that is registered later only gets the documents that are already stored in the asynchronous
fixture, `TestFixture.createAsync(...)`.

Deleting documents or a whole collection: `/docs/sdk/manuals/documents`. All maintenance operations:
`/docs/sdk/operations/search-maintenance`.
