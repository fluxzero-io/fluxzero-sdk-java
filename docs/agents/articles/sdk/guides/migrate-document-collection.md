# Migrate a document collection

This guide shows how to bring documents that are already stored to a new shape, so that a search finds them by the new
fields. The example is a collection of release notes whose field `title` becomes `headline`.

If documents must go to another collection, see "Move documents to another collection" in
`/docs/sdk/deep-dives/documents`.

## 1. Raise the revision and add an upcaster

```java
@Revision(1)
@Searchable(collection = "release-notes")
public record ReleaseNote(@EntityId BuildId buildId, String headline, Instant publishedAt) {
}

@Component
public class ReleaseNoteUpcaster {
    @Upcast(type = "com.example.shop.releases.ReleaseNote", revision = 0)
    ObjectNode fromRevision0(ObjectNode document) {
        document.set("headline", document.remove("title"));
        return document;
    }
}
```

If a field only gets `@Facet` or `@Sortable`, raise the revision and leave out the upcaster. More about upcasters is in
`/docs/sdk/manuals/versioning`.

## 2. Store the documents again

```java
@Component
@Consumer(name = "release-notes-to-revision-1", minIndex = 0)
public class ReleaseNoteMigration {
    @HandleDocument
    ReleaseNote on(ReleaseNote note) {
        return note;
    }
}
```

1. Use a new consumer name and `minIndex = 0`, so that the handler gets every document.
2. Return the document. It is stored again in the current revision.

When a returned document is stored, and when it is not, is in `/docs/sdk/deep-dives/documents`.

## 3. Test the upcaster

```java
TestFixture.create(new ReleaseNoteUpcaster())
        .whenUpcasting("/releases/release-note-revision-0.json")
        .expectResult("/releases/release-note.json");
```

## 4. Deploy, and remove the handler

Deploy the application. When a search on `headline` finds the old documents, remove `ReleaseNoteMigration` in a next
release. Keep the upcaster.

## See also

- `/docs/sdk/manuals/documents`: storing, finding and deleting documents.
- `/docs/sdk/deep-dives/documents`: moving documents, and what a `@HandleDocument` method gets and returns.
