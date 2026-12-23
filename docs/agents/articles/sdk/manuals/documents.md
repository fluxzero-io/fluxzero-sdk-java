# Store a searchable document that is not a Model

`io.fluxzero.sdk.Fluxzero#index`, `io.fluxzero.sdk.Fluxzero#prepareIndex`,
`io.fluxzero.sdk.tracking.handling.HandleDocument`

## Purpose

Fluxzero has a document store that can be searched. Fluxzero uses it itself: a searchable Model, a Model that is
stored as a document, a snapshot and a `@Stateful` handler are all documents in it, and the application writes
nothing for that.

An application can also keep search collections of its own in the store, for what is none of those: a document
that comes from another system, or a file. `Fluxzero.index` stores such an object, and `Fluxzero.search` finds it
like any other document.

A collection of your own is not for the state of the application. A fact that commands decide on is a Model; see
`/docs/sdk/manuals/model`. A view on Models is a search or a `@Stateful` handler; see `/docs/sdk/manuals/search`
and `/docs/sdk/manuals/stateful`.

## Store, replace and delete

A document has an ID, a collection and, when it needs one, a time range: a start and an end.

```java
@Searchable(collection = "release-notes", timestampPath = "publishedAt")
public record ReleaseNote(@EntityId String noteId, String text, Instant publishedAt) {
}

public class ReleaseNotes {
    @HandleEvent
    void on(BuildPublished event) {
        Fluxzero.index(new ReleaseNote(event.buildId(), event.summary(), event.publishedAt()));
    }

    @HandleEvent
    void on(BuildWithdrawn event) {
        Fluxzero.deleteDocument(event.buildId(), "release-notes");
    }
}

public record FindReleaseNotes(String term, Integer page) implements Request<List<ReleaseNote>> {
    @HandleQuery
    List<ReleaseNote> handle() {
        return Fluxzero.search(ReleaseNote.class)
                .lookAhead(term)
                .skip((page == null ? 0 : page) * 20)
                .fetch(20, ReleaseNote.class);
    }
}
```

`@Searchable` names the collection and `@EntityId` marks the ID. Storing a document with an ID that is already in
the collection replaces it. `timestampPath` gives the document its time. Without a sort a search gives the
documents by time, the newest first.

| Need | Use |
| --- | --- |
| Store or replace a document | `Fluxzero.index(document)` |
| An ID or collection that the class does not give, or store only when the ID is new | `Fluxzero.prepareIndex(document).id(id).collection("remarks").ifNotExists(true).index()` |
| Use the stored document in the same method | `Fluxzero.prepareIndex(document).indexAndWait()` |
| A time range, from a start to an end | `timestampPath = "from", endPath = "until"` in `@Searchable` |
| Find documents | `Fluxzero.search(ReleaseNote.class)` in a query; see `/docs/sdk/manuals/search` |
| One document by its ID | `Fluxzero.getDocument(id, ReleaseNote.class)`, an `Optional` |
| Delete a document, or a whole collection | `Fluxzero.deleteDocument(id, "release-notes")`, `Fluxzero.deleteCollection("release-notes")` |
| Keep a field out of the search but in the document | `@SearchExclude` on the field |

Test it through the query, like everything else that is read:

```java
TestFixture.create(new ReleaseNotes())
        .givenEvents("/releases/build-42-published.json", "/releases/build-42-superseded.json")
        .whenQuery(new FindReleaseNotes("build", null))
        .expectResult("/releases/build-42-notes.json");
```

## React to stored documents

```java
public class ReleaseNoteWatcher {
    @HandleDocument("release-notes")
    void on(ReleaseNote note) {
        ...
    }
}
```

The method gets the documents of a collection as they are stored, much like an event handler gets events. A
method that returns a document changes the collection; that is how stored documents get a new shape, see
`/docs/sdk/guides/migrate-document-collection`.

## Edge cases

- **A handler does not have to wait.** `Fluxzero.index` returns a future. The consumer of the handler waits for
  it before it counts the message as done, and a failure goes to its error handling. Use `indexAndWait()` only
  when the same method goes on with the stored document.
- **Without an ID every call adds a document.** Give a document that is stored again an ID that follows from the
  thing it is about, such as the build ID.
- **`Fluxzero.index(document, x)` takes a collection**, not an ID. Give an ID with `@EntityId` or `.id(...)`.
- **Without `@Searchable` the collection is the class name.**
- **Time.** `since(t)` finds a time range that ends at or after `t`, `before(t)` one that starts before `t`. A
  document without a time matches every `since` and `before`.
- **`@SearchExclude` takes everything below it out.** On a field with a nested object, nothing inside is found.
  To keep one field of the nested class out, put `@SearchExclude` on that field. To keep only one in, put
  `@SearchExclude` on the nested class and `@SearchInclude` on that field.
- **Returning `null` deletes.** A `@HandleDocument` method whose return type is the type of the document deletes
  the document when it returns `null`. A `void` method, or one that returns another type, changes nothing.
- **Only the latest version is certain.** A handler skips versions of a document that were replaced before it
  read them. For work that must see every change, handle the event.

## Do not

| Do not | Use instead |
| --- | --- |
| Index a Model by hand, or keep a copy of a Model in a collection | `@Model(searchable = true)`; see `/docs/sdk/manuals/search` |
| Keep state that commands decide on in a collection | A Model |
| Create a new ID each time the same thing is stored | An ID that follows from the thing, in an `@EntityId` field |
| A database or a map of your own for a list that is searched | A search collection |
| `fetchAll()` for a list on a screen | `skip` and `fetch` with a page size |
| Check the collection in a test with `whenSearching` | `whenQuery` with the query that the application offers |

## Types

```java
import io.fluxzero.common.search.SearchExclude;
import io.fluxzero.common.search.SearchInclude;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.modeling.EntityId;
import io.fluxzero.sdk.persisting.search.Searchable;
import io.fluxzero.sdk.tracking.handling.HandleDocument;
```

## More

Metadata on a document and the other options of an index operation are in the Javadoc of
`io.fluxzero.sdk.persisting.search.IndexOperation`; what a handler waits for is in the Javadoc of
`Consumer.awaitOutgoingWrites`. Moving and deleting many documents at once is in
`/docs/sdk/operations/search-maintenance`. For an exceptional case that needs a plain value by key there is
also a key-value store, `Fluxzero.keyValueStore()`; see its Javadoc. Use documents otherwise.
