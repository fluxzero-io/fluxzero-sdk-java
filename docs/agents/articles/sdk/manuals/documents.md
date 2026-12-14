# Store a searchable document that is not a Model

`io.fluxzero.sdk.Fluxzero#index`, `io.fluxzero.sdk.tracking.handling.HandleDocument`

## Purpose

A Model with `searchable = true` and a `@Stateful` handler are stored as searchable documents by themselves. Now
and then an application has to find something that is neither: a record that comes from another system, or a line
in a list that only exists to be searched. `Fluxzero.index` stores such an object as a document, and
`Fluxzero.search` finds it like any other.

This is not for the state of the application. A fact that commands decide on is a Model; see
`/docs/sdk/manuals/model`. A view on Models that are already there is a search or a `@Stateful` handler; see
`/docs/sdk/manuals/search` and `/docs/sdk/manuals/stateful`.

## Store, replace and delete

```java
@Searchable(collection = "release-notes", timestampPath = "publishedAt")
public record ReleaseNote(@EntityId String noteId, String text, Instant publishedAt) {
}

public class ReleaseNotes {
    @HandleEvent
    void on(BuildPublished event) {
        Fluxzero.prepareIndex(new ReleaseNote(event.buildId(), event.summary(), event.publishedAt()))
                .indexAndWait();
    }

    @HandleEvent
    void on(BuildWithdrawn event) {
        Fluxzero.deleteDocument(event.buildId(), "release-notes").join();
    }
}

public record FindReleaseNotes(String term) implements Request<List<ReleaseNote>> {
    @HandleQuery
    List<ReleaseNote> handle() {
        return Fluxzero.<ReleaseNote>search("release-notes").lookAhead(term).fetchAll();
    }
}
```

`@Searchable` names the collection and `@EntityId` marks the ID of the document. Storing a document with an ID that
is already in the collection replaces it, so a second `BuildPublished` for the same build leaves one release note
with the later text.

| Need | Use |
| --- | --- |
| Store or replace a document, and wait until it is stored | `Fluxzero.prepareIndex(document).indexAndWait()` |
| The collection and ID of the document | `@Searchable(collection = "...")` on the class and `@EntityId` on a field |
| A collection or ID that the class does not give | `Fluxzero.prepareIndex(document).id(id).collection("remarks").indexAndWait()` |
| Store only when the ID is not there yet | `.ifNotExists(true)` before `indexAndWait()` |
| The time of the document, for `since`, `before` and sorting by time | `timestampPath = "publishedAt"` in `@Searchable` |
| Find documents | `Fluxzero.search("release-notes")`, or `Fluxzero.search(ReleaseNote.class)` |
| One document by its ID | `Fluxzero.getDocument(id, ReleaseNote.class)`, an `Optional` |
| Delete one document | `Fluxzero.deleteDocument(id, "release-notes")` |
| Delete a whole collection | `Fluxzero.deleteCollection("release-notes")` |
| A document that holds from one time to another | `timestampPath = "from", endPath = "until"` in `@Searchable` |
| Keep a field out of the search but in the document | `@SearchExclude` on the field |
| Keep a whole class out of the search, except some fields | `@SearchExclude` on the class, `@SearchInclude` on those fields |
| A label on the document that is not a field of the class | `.addMetadata("source", "csv")` before `indexAndWait()` |
| Find documents by such a label | `.matchMetadata("source", "csv")` on the search |

Searching a collection works as in `/docs/sdk/manuals/search`: the same constraints, sorting and facets.

## In a test

```java
TestFixture.create(new ReleaseNotes())
        .givenEvents("/releases/build-42-published.json")
        .whenEvent("/releases/build-42-superseded.json")
        .expectNoErrors()
        .andThen()
        .whenSearching("release-notes", search -> search)
        .expectResult("/releases/build-42-note-superseded.json");
```

`whenSearching` gives the list of documents in the collection. The expected file holds a list with one release
note. Test the query that the application offers in the same way, with `whenQuery`.

## React to stored documents

A method with `@HandleDocument` gets every document that is stored in a collection, much like an event handler
gets events.

```java
public class ReleaseNoteWatcher {
    @HandleDocument("release-notes")
    void on(ReleaseNote note) {
        ...
    }
}
```

It gets the latest version of each document. When a document is stored twice shortly after each other, the
handler can get both versions or only the second one. A method that returns a value changes the collection: a
document of a higher revision replaces the stored one, and `null` deletes it. Changing the shape of stored
documents this way is described in `/docs/sdk/manuals/versioning`.

## Edge cases

- **Without an ID every call adds a document.** A class without `@EntityId`, stored twice without `.id(...)`,
  gives two documents. A document that is stored again for the same thing needs an ID that follows from that
  thing, such as the build ID.
- **`Fluxzero.index(document, x)` takes a collection.** The second argument of the two-argument call is the
  collection, so `Fluxzero.index(remark, "r1")` stores the remark in a collection named `r1`. Give the ID with
  `.id(...)` or with the three-argument call `Fluxzero.index(document, id, collection)`.
- **Without `@Searchable` the collection is the class name.** `Fluxzero.search(Remark.class)` and
  `Fluxzero.search("Remark")` both find it.
- **`Fluxzero.index(...)` does not wait.** It returns a future. In a handler use `indexAndWait()`, or the document
  may be stored after the handler has finished, and a failure is then not seen.
- **A document without a time.** With `timestampPath`, a document whose time is `null` matches every `since` and
  `before`.
- **A period.** With `endPath` the document holds from its start up to and including its end. `since(t)` finds it
  when its end is at or after `t`, `before(t)` when its start is before `t`, and `inPeriod(a, b)` when the two
  overlap. A document with a start and no end holds from its start onward. An end before the start is stored as an
  end equal to the start.
- **An excluded field.** Text in a field with `@SearchExclude` is not found by `lookAhead` or `match`, also not
  when the search names that field. The document that a search returns still has the value.
- **`@SearchInclude` does not reach into an excluded field.** An excluded field is left out with everything in it,
  so `@SearchInclude` on a field of the nested class has no effect. Put `@SearchInclude` on the field that holds
  the nested object, and `@SearchExclude` on the fields inside it that must stay out.
- **Metadata is searched as text.** `lookAhead("csv")` and a `match` without a path also find a document that has
  `csv` as a metadata value.
- **Storing again replaces the metadata too.** A document that is stored again without `addMetadata` has no
  metadata left.
- **The `Metadata` parameter of a `@HandleDocument` method is not the metadata of the document.** It is empty for a
  document stored with `addMetadata`. Read the metadata of a found document with
  `Fluxzero.search(...).streamHits()` and `SearchHit.getMetadata()`.
- **Deleting what is not there** gives no error.
- **A handler that returns `null` deletes.** A `@HandleDocument` method with a return type removes the document
  when it returns `null`. Give the method `void` when it only reads.
- **Only the latest version is certain.** A `@HandleDocument` handler skips versions of a document that were
  replaced before it read them. A handler that starts later gets each document once, in its latest version. Do not
  use it for work that must see every change; that is an event handler.

## Do not

| Do not | Use instead |
| --- | --- |
| Index a Model by hand, or keep a copy of a Model in a collection | `@Model(searchable = true)`; see `/docs/sdk/manuals/search` |
| Keep state that commands decide on in a collection | A Model |
| Create a new ID each time the same thing is stored | An ID that follows from the thing, in an `@EntityId` field |
| `Fluxzero.index(document, id)` to give an ID | `Fluxzero.prepareIndex(document).id(id)...`, or an `@EntityId` field |
| Drop the future of `Fluxzero.index(...)` in a handler | `Fluxzero.prepareIndex(document).indexAndWait()` |
| A database or a map of your own for a list that is searched | A collection |

## Types

```java
import io.fluxzero.common.search.SearchExclude;
import io.fluxzero.common.search.SearchInclude;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.modeling.EntityId;
import io.fluxzero.sdk.persisting.search.Searchable;
import io.fluxzero.sdk.tracking.handling.HandleDocument;
import io.fluxzero.sdk.tracking.handling.HandleEvent;
import io.fluxzero.sdk.tracking.handling.HandleQuery;
import io.fluxzero.sdk.tracking.handling.Request;
```

## More

The other options of an index operation are in the Javadoc of
`io.fluxzero.sdk.persisting.search.IndexOperation`. Moving and deleting many documents at once is in
`/docs/sdk/operations/search-maintenance`.
