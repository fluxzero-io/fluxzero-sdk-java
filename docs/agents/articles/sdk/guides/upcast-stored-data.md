# Upcast stored data

This guide shows how to change a class whose data is already stored. Use it when a field of a command, event,
document or Model is renamed, moved, or gets another type.

Fluxzero never rewrites a stored message. An upcaster brings the old JSON to the current shape each time it is read,
so the rest of the application only sees the new class.

The example is a command `AddProduct` with a price that was a number. Now the price also has a currency.

## Is an upcaster needed?

| The change | What to do |
| --- | --- |
| The application has never run in production | Change the class; there is no old data |
| A new field that may be `null`, or a field that is gone | Nothing |
| A field is renamed, moved, or gets another type | The steps below |
| A value of an enum is renamed or gone | The steps below; otherwise the old value cannot be read |
| Only the name or the package of the class changes | A type alias; see `/docs/sdk/serialization/type-aliases` |

## 1. Raise the revision

```java
@Revision(1)
public record AddProduct(@NotNull ProductId productId, @NotNull String name, @NotNull Money price) {
    @Apply
    Product apply() {
        return new Product(productId, name, price);
    }
}
```

A class without `@Revision` has revision 0. Do not forget this step: without it new data is stored as revision 0 as
well, and the upcaster also changes the new data.

## 2. Write the upcaster

```java
@Component
public class AddProductUpcaster {
    @Upcast(type = "com.example.shop.catalog.api.AddProduct", revision = 0)
    ObjectNode priceWithCurrency(ObjectNode json) {
        JsonNode amount = json.remove("price");
        json.putObject("price").put("currency", "EUR").set("amount", amount);
        return json;
    }
}
```

`type` and `revision` are those of the stored data. The result has the next revision.

- Carry over every old value. Fill in a fixed value, such as `EUR`, only when it was true for all old data.
- Use only the JSON that comes in. Do not query, send a message or read the clock: the upcaster runs again at each
  read and must always give the same result.
- A later change gets its own method, with `revision = 1`. Data of revision 0 then goes through both. Never change or
  remove an upcaster that is in production.

## 3. Test it with old data

Put the old JSON in a file, with the type and the revision it was stored with:

```json
{
  "@class": "com.example.shop.catalog.api.AddProduct",
  "@revision": 0,
  "productId": "p1",
  "name": "Desk lamp",
  "price": 12.50
}
```

Test the upcaster, and test that a Model can still be built from its old events:

```java
final TestFixture fixture = TestFixture.create(new AddProductUpcaster());

@Test
void anOldPriceGetsACurrency() {
    fixture.whenUpcasting("/catalog/add-product-revision-0.json")
            .expectResult("/catalog/add-product.json");
}

@Test
void aProductIsBuiltFromItsOldEvent() {
    fixture.givenModelEvents(new ProductId("p1"), "/catalog/add-product-revision-0.json")
            .whenQuery(new GetProduct(new ProductId("p1")))
            .expectResult("/catalog/product.json");
}
```

## 4. Check the other stored types

An upcaster works on one stored type. Look for each stored type that has the changed field:

- **Another command or event with a `Money`.** Give it a new revision too. One method can serve several types:

  ```java
  @Upcast(type = "com.example.shop.catalog.api.AddProduct", revision = 0)
  @Upcast(type = "com.example.shop.catalog.api.ChangePrice", revision = 0)
  ObjectNode priceWithCurrency(ObjectNode json) { ... }
  ```

- **The Model or a document.** When its own shape changes and it can be searched, it needs a revision and an upcaster
  as well. A search still looks at the old shape until the document is stored again; see
  `/docs/sdk/guides/migrate-document-collection` and, for a Model, `/docs/sdk/models/migration-testing`.

## Other changes

### The class also gets another name

Take and return `Data`, and set the new type and revision:

```java
@Upcast(type = "com.example.shop.catalog.api.CreateProduct", revision = 0)
Data<ObjectNode> toAddProduct(Data<ObjectNode> data) {
    JsonNode amount = data.getValue().remove("price");
    data.getValue().putObject("price").put("currency", "EUR").set("amount", amount);
    return data.withType("com.example.shop.catalog.api.AddProduct").withRevision(1);
}
```

### One event becomes two

Return a stream. Each part has its own type and revision, and the order of the stream is the order of the events:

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

Test it with a file that has the old event. `whenUpcasting` gives a list, so `rename-and-status.json` is an array with
both events:

```java
final TestFixture fixture = TestFixture.create(new ChangeProductUpcaster());

@Test
void anOldChangeBecomesTwoEvents() {
    fixture.whenUpcasting("/catalog/change-product-revision-0.json")
            .expectResult("/catalog/rename-and-status.json");
}

@Test
void aProductIsBuiltFromTheOldChange() {
    fixture.givenModelEvents(new ProductId("p1"),
                    "/catalog/add-product.json", "/catalog/change-product-revision-0.json")
            .whenQuery(new GetProduct(new ProductId("p1")))
            .expectResult("/catalog/changed-product.json");
}
```

### An event is no longer needed

A `void` method drops it. Handlers no longer get the event, and a Model is built without it:

```java
@Upcast(type = "com.example.shop.catalog.api.ProductViewed", revision = 0)
void drop(ObjectNode json) {
}
```

### The metadata changes

Return `Metadata`. The payload stays the same and gets the next revision:

```java
@Upcast(type = "com.example.shop.catalog.api.AddProduct", revision = 1)
Metadata addSource(Metadata metadata) {
    return metadata.with("source", "import");
}
```

To use metadata for a field of the payload, add a parameter `Metadata` to an ordinary upcaster. A document and a JSON
file in a test have no message metadata, and reading them then fails. Make the parameter `@Nullable`, or test with a
`SerializedMessage` instead of a file when the method returns `Metadata`.

## When it goes wrong

| Mistake | What happens |
| --- | --- |
| No upcaster for a renamed or moved field | The field is `null`, without an error |
| No upcaster for a field with another type | Handlers skip the old message, and a Model with that event cannot be loaded |
| The class is renamed without an alias or upcaster | The same |
| An upcaster that throws | The same |
| A step is missing, such as 0 to 1 when the class has revision 2 | The data is read as it is; a moved field is `null` |
| Two upcasters for the same type and revision | The application does not start |

During a release the old version may still run next to the new one. It can read data with a higher revision, but a
field that it does not find there is `null`. When that is a problem, stop the old version first.

## See also

- `/docs/sdk/manuals/versioning`: the rules in short.
- `/docs/sdk/deep-dives/downcasting`: give an older shape to a client.
- `/docs/sdk/manuals/test-json`: JSON files in tests.
