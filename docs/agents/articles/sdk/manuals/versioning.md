# Versioning and upcasting

`io.fluxzero.common.serialization.Revision`, `io.fluxzero.sdk.common.serialization.casting.Upcast`

## Purpose

Everything that Fluxzero stores stays as it was written: commands, events, documents, the state of a Model. When
the class changes, the old data keeps its old shape. A revision on the class and an upcaster for the old shape
let the application read both: the stored data is brought to the current shape each time it is read, and is
never rewritten.

| The change | What is needed |
| --- | --- |
| A new field that may be absent | Nothing; old data gets `null` for it |
| A field that is removed | Nothing |
| A field that is renamed, moved or gets another type | A higher `@Revision` and an `@Upcast` for the old one |
| A value of an enum that is renamed or removed | The same |
| Only the name or the package of the class | A type alias; see `/docs/sdk/serialization/type-aliases` |
| The name of the class and its fields | An `@Upcast` that returns `Data` with the new type and revision |
| One message becomes several | An `@Upcast` that returns a `Stream` of `Data` |
| A message that is no longer needed | An `@Upcast` that returns `void` |
| Metadata of a message | An `@Upcast` that returns `Metadata` |

## Change a field

The command `RenameProduct` had a `name`; now it carries `details` with the name in it.

```java
@Revision(1)
public record RenameProduct(@NotNull ProductId productId, @NotNull @Valid ProductDetails details) {
    @Apply
    Product apply(Product product) {
        return product.withDetails(details);
    }
}

@Component
public class RenameProductUpcaster {
    @Upcast(type = "com.example.shop.catalog.api.RenameProduct", revision = 0)
    ObjectNode fromRevision0(ObjectNode payload) {
        payload.putObject("details").set("name", payload.remove("name"));
        return payload;
    }
}
```

`@Revision` says which shape the class has now; a class without it has revision 0. `@Upcast` names the stored
type and the revision that the method takes, and the method returns the JSON of the next revision.

## Rename a class and change its fields

Take and return `Data`, and set the new type and revision. Here `ChangeProductName` became `RenameProduct`:

```java
@Upcast(type = "com.example.shop.catalog.api.ChangeProductName", revision = 0)
Data<ObjectNode> toRenameProduct(Data<ObjectNode> data) {
    ObjectNode payload = data.getValue();
    payload.putObject("details").set("name", payload.remove("name"));
    return data.withType("com.example.shop.catalog.api.RenameProduct").withRevision(1);
}
```

## Split a message

Return a stream. Each part has its own type and revision, and the order of the stream is the order of the messages:

```java
@Upcast(type = "com.example.shop.catalog.api.ChangeProduct", revision = 0)
Stream<Data<JsonNode>> split(Data<JsonNode> old) {
    JsonNode json = old.getValue();
    JsonNode rename = JsonUtils.newObjectNode("productId", json.get("productId"), "name", json.get("name"));
    JsonNode status = JsonUtils.newObjectNode("productId", json.get("productId"), "status", json.get("status"));
    return Stream.of(
            new Data<>(rename, "com.example.shop.catalog.api.RenameProduct", 0, old.getFormat()),
            new Data<>(status, "com.example.shop.catalog.api.SetProductStatus", 0, old.getFormat()));
}
```

A part goes through the upcasters of its own type. `RenameProduct` is given here with revision 0, so it becomes
revision 1.

## Drop a message

Handlers no longer get the message, and a Model is built without it:

```java
@Upcast(type = "com.example.shop.catalog.api.ProductViewed", revision = 0)
void drop(ObjectNode json) {
}
```

## Change metadata

The payload stays the same and gets the next revision, so `ProductImported` has `@Revision(1)`:

```java
@Upcast(type = "com.example.shop.catalog.api.ProductImported", revision = 0)
Metadata addSource(Metadata metadata) {
    return metadata.with("source", "import");
}
```

To use metadata for a field of the payload, add a parameter `Metadata` to an ordinary upcaster. A document and a JSON
file in a test have no message metadata, and reading them then fails. Make the parameter `@Nullable`, or test with a
`SerializedMessage` instead of a file when the method returns `Metadata`.

## Testing

The old shape is a JSON file with the type and the revision it was stored with:

```json
{
  "@class": "com.example.shop.catalog.api.RenameProduct",
  "@revision": 0,
  "productId": "p1",
  "name": "Desk lamp"
}
```

```java
final TestFixture fixture = TestFixture.create(new RenameProductUpcaster());

@Test
void anOldRenameHasDetails() {
    fixture.givenCommands("/catalog/add-product.json")
            .whenCommand("/catalog/rename-product-revision-0.json")
            .expectEvents("/catalog/rename-product.json");
}
```

The file goes through the upcaster and then through the application, as stored data does. A file with an expected
result has the current shape and no `@revision`.

| Need | Use |
| --- | --- |
| Test only the upcaster | `whenUpcasting("/catalog/rename-product-revision-0.json").expectResult(...)` |
| Test an upcaster that splits | The same; the expected file is an array with all parts |
| Build a Model from an old message that is split or dropped | `givenModelEvents(new ProductId("p1"), "/catalog/add-product.json", "/catalog/change-product-revision-0.json")`; `givenCommands` fails when an old command becomes two or none |
| Build a Model from old data that the current rules refuse | `givenModelEvents(...)`; it does not check rules and constraints, `givenCommands` does |

## Without a correct upcaster

| Situation | Result |
| --- | --- |
| No upcaster for a renamed or moved field | The field is `null`, without an error |
| No upcaster for a field with another type or for an enum value that is gone | Handlers skip the old message, and a Model with that event cannot be loaded |
| A class that is renamed without an alias or upcaster | The same |
| An upcaster that throws | The same |
| `@Revision` is not raised | New data is stored as revision 0 too, and the upcaster also changes the new data |
| A step is missing, such as 0 to 1 when the class has revision 2 | The data is read as it is; a moved field is `null` |
| Two upcasters for the same type and revision | The application does not start |

## Edge cases

- **Several revisions.** One upcaster per step: from 0 to 1, from 1 to 2. Data of revision 0 goes through both.
- **A value type inside other types.** An upcaster works on a stored type as a whole. When a value type such as
  `ProductDetails` changes, every stored type that holds it gets a new revision and an upcaster. One method can have
  an `@Upcast` for each of them.
- **An upcaster in production.** It usually stays as it is; a new change gets a new revision. Repairing a bug in it is
  fine, and old messages are then read correctly. A document that was stored with the wrong result keeps it until it is
  stored again. Remove an upcaster when its result is no longer needed.
- **During a release.** The old version of the application can read data with a higher revision, but a field that it
  does not find there is `null`. When that is a problem, stop the old version first.
- **Search.** A search looks at the stored shape, so it does not find a renamed field in old documents until they are
  stored again; see `/docs/sdk/guides/migrate-document-collection`.
- **Registration.** In a Spring application an upcaster class is a bean. In a test it is passed to
  `TestFixture.create(...)` like a handler.

## Do not

| Do not | Use instead |
| --- | --- |
| Keep the old field next to the new one "for old data" | A revision and an upcaster |
| Fill in a made-up value for data that the old shape has | Carry the old value over |
| Accept both shapes in `@Apply` or in a handler | An upcaster, so the rest of the code sees one shape |
| Query, send a message or read the clock in an upcaster | Only the JSON that comes in; the upcaster runs again at each read |
| Write an upcaster for a field that was only added | Nothing; it is `null` for old data |
| Write an upcaster in an application that has never run in production | Change the class; there is no old data |

## Types

```java
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.fluxzero.common.api.Data;
import io.fluxzero.common.api.Metadata;
import io.fluxzero.common.serialization.JsonUtils;
import io.fluxzero.common.serialization.Revision;
import io.fluxzero.sdk.common.serialization.casting.Upcast;
```

## More

`/docs/sdk/guides/upcast-stored-data` takes you through one change step by step. `/docs/sdk/deep-dives/downcasting`
describes how to keep giving a client an older shape, and `/docs/sdk/testing/revisioned-json` the JSON files for old
data.
