# Change the shape of stored data

`io.fluxzero.common.serialization.Revision`, `io.fluxzero.sdk.common.serialization.casting.Upcast`

## Purpose

Everything that Fluxzero stores stays as it was written: commands, events, documents, the state of a Model. When
the class changes, the old data keeps its old shape. A revision on the class and an upcaster for the old shape
let the application read both: the stored data is brought to the current shape each time it is read, and is
never rewritten.

## A changed payload

The command `RenameProduct` had a `name`; now it carries `details` with the name in it.

```java
@Revision(1)
public record RenameProduct(@NotNull ProductId productId, ProductDetails details) {
    @Apply
    Product apply(Product product) {
        return product.withDetails(details);
    }
}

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

| The change | What is needed |
| --- | --- |
| A new field that may be absent | Nothing; old data gets `null` for it |
| A field that is removed | Nothing |
| A field that is renamed, moved or gets another type | A higher `@Revision` and an `@Upcast` for the old one |
| A class that is renamed or moved | A type alias; see `/docs/sdk/serialization/type-aliases` |

## Test it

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
TestFixture.create().registerCasters(new RenameProductUpcaster())
        .givenCommands("/catalog/add-product.json")
        .whenCommand("/catalog/rename-product-revision-0.json")
        .expectEvents(new RenameProduct(new ProductId("p1"), new ProductDetails("Desk lamp")));
```

The file goes through the upcaster and then through the application, as stored data does. To test the upcaster
alone: `whenUpcasting("/catalog/rename-product-revision-0.json").expectResult(...)`.

## Options

- **Several revisions.** One upcaster per step: from 0 to 1, from 1 to 2. Data of revision 0 goes through both.
- **Another type as well.** A method that takes and returns `Data<JsonNode>` can change the type and the
  revision: `data.withType("...").withRevision(2)`.
- **An older shape for a caller.** `@Downcast` is the other way round: it brings a current value to an older
  revision, with `Fluxzero.downcast(value, revision)`. Use it to keep answering a client of an API in the shape
  that the client was built for.
- **An event that becomes several, or disappears.** See `/docs/sdk/serialization/split-event-upcasters`.

## Edge cases

- **No upcaster for an old shape.** Nothing fails: the old data is read into the new class and a field that is
  not there is `null`. This is by design, so a change of shape without an upcaster loses the value without a
  sign.
- **A class that is renamed or moved without a type alias.** A handler skips a message of a type that it does
  not know. Old messages of the moved class are then no longer handled, and nothing fails.
- **Rewrite stored documents.** An upcaster works each time a document is read; the stored document and what a
  search finds keep the old shape. A handler with `@HandleDocument` that returns the document stores it in the
  current shape; see `/docs/sdk/search/document-lifecycle`.
- **Registering.** In a Spring application an upcaster class is a bean. In a test it is registered with
  `registerCasters`; passing it to `TestFixture.create(...)` only registers it as a handler.
- **A value type inside other types.** An upcaster works on a stored type as a whole. When a value type such as
  `ProductDetails` changes, every stored type that holds it gets a new revision and an upcaster.
- **The Model itself.** The state of a Model is rebuilt from its events, so the events get the upcasters. The
  Model class needs a revision only when its stored state or its searchable document must be read in the old
  shape; see `/docs/sdk/models/migration`.
- **Is there old data?** An application that has never run in production has none. Then change the class and
  write no upcaster.

## Do not

| Do not | Use instead |
| --- | --- |
| Keep the old field next to the new one "for old data" | A revision and an upcaster |
| Fill in a made-up value for data that the old shape has | Carry the old value over |
| Accept both shapes in `@Apply` or in a handler | An upcaster, so the rest of the code sees one shape |
| Write an upcaster for a field that was only added | Nothing; it is `null` for old data |
| Write an upcaster in an application that has never run in production | Change the class; there is no old data |

## Types

```java
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.fluxzero.common.api.Data;
import io.fluxzero.common.serialization.Revision;
import io.fluxzero.sdk.common.serialization.casting.Downcast;
import io.fluxzero.sdk.common.serialization.casting.Upcast;
```

## More

`/docs/sdk/serialization` describes serialization as a whole, `/docs/sdk/testing/revisioned-json` the JSON files
for old data, and `/docs/sdk/serialization/metadata-upcasting` a change of metadata.
