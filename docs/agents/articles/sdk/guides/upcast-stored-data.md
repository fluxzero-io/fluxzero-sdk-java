# Upcast stored data

This guide shows how to change a class whose data is already stored. Use it when a field of a command, event,
document or Model is renamed, moved, or gets another type.

The example is a command `AddProduct` with a price that was a number. Now the price also has a currency.

If the application has never run in production, only change the class. For another change, such as a new field, another
class name or a message that is split, first look in the table of `/docs/sdk/manuals/versioning`.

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

A class without `@Revision` has revision 0. Without this step the upcaster also changes new data.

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

1. Give `type` and `revision` the values of the stored data.
2. Carry over every old value. Fill in a fixed value, such as `EUR`, only when it was true for all old data.
3. Use only the JSON that comes in. Do not query, send a message or read the clock.

If the class changes again later, or a shipped upcaster has a bug, see "Edge cases" in
`/docs/sdk/manuals/versioning`.

## 3. Test with old data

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

Test the upcaster by itself, and test that the application still handles the old command:

```java
final TestFixture fixture = TestFixture.create(new AddProductUpcaster());

@Test
void anOldPriceGetsACurrency() {
    fixture.whenUpcasting("/catalog/add-product-revision-0.json")
            .expectResult("/catalog/add-product.json");
}

@Test
void aProductIsMadeFromAnOldCommand() {
    fixture.givenCommands("/catalog/add-product-revision-0.json")
            .whenQuery(new GetProduct(new ProductId("p1")))
            .expectResult("/catalog/product.json");
}
```

## 4. Change the other stored types

Look for each stored type that has the changed field, and give each a revision and an upcaster. One method can serve
several types:

```java
@Upcast(type = "com.example.shop.catalog.api.AddProduct", revision = 0)
@Upcast(type = "com.example.shop.catalog.api.ChangePrice", revision = 0)
ObjectNode priceWithCurrency(ObjectNode json) { ... }
```

If a Model or a document with the field can be searched, also store it again; see
`/docs/sdk/guides/migrate-document-collection` and, for a Model, `/docs/sdk/models/migration-testing`.

## See also

- `/docs/sdk/manuals/versioning`: rename a class, split or drop a message, change metadata, and what happens without a
  correct upcaster.
- `/docs/sdk/deep-dives/downcasting`: give an older shape to a client.
- `/docs/sdk/manuals/test-json`: JSON files in tests.
