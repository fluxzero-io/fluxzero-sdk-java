# Downcasting

`io.fluxzero.sdk.common.serialization.casting.Downcast`, `io.fluxzero.sdk.Fluxzero`

## Purpose

An upcaster brings old data to the current shape. A downcaster does the reverse: it brings a current value to an older
shape. Use it for a reader outside the application that was built for that shape. Start with
`/docs/sdk/manuals/versioning`.

| Need | Use |
| --- | --- |
| Keep an old version of a web API | `Fluxzero.downcast(value, revision)` in the old endpoint |
| Keep sending the old shape to a partner | The same call, for the body of the web request |
| Accept the old shape from a client | A record with the old fields; a downcaster is not for this |

Fluxzero never downcasts by itself. Data is always stored in the current shape.

## Old API versions

`ProductView` had a `price` that was a number. It became an amount with a currency, and the class got revision 1.
The downcaster describes the way back:

```java
@Revision(1)
public record ProductView(ProductId productId, String name, Money price) {
}

@Component
public class ProductViewDowncaster {
    @Downcast(type = "com.example.shop.catalog.api.ProductView", revision = 1)
    ObjectNode priceAsNumber(ObjectNode json) {
        json.set("price", json.at("/price/amount"));
        return json;
    }
}
```

`revision` is the revision that the method takes. The result has the revision before it.

The new endpoint returns the class. The old one returns the old shape of the same value:

```java
@Component
public class ProductEndpoint {
    @HandleGet("/v2/products/{productId}")
    ProductView get(@PathParam ProductId productId) {
        return Fluxzero.queryAndWait(new GetProductView(productId));
    }

    @HandleGet("/v1/products/{productId}")
    Object getRevision0(@PathParam ProductId productId) {
        return Fluxzero.downcast(Fluxzero.queryAndWait(new GetProductView(productId)), 0);
    }
}
```

`downcast` returns JSON, not a `ProductView`. The number is the revision that the client knows, not the version in
the path. With a later revision 2 only a second method is added, `revision = 2`; the call with `0` then goes through
both.

## Lists and nested values

`downcast` looks only at the value itself. Downcast each element:

```java
@HandleGet("/v1/products")
List<Object> getAllRevision0() {
    return Fluxzero.queryAndWait(new GetProductViews()).stream()
            .map(product -> Fluxzero.downcast(product, 0))
            .toList();
}
```

The same goes for a value inside another one. When `Catalog` has a list of `ProductView`, `Catalog` itself needs a
revision and a downcaster that changes the list.

## Requests to external systems

```java
@HandleEvent
void on(PriceChanged event) {
    Fluxzero.sendWebRequestAndWait(WebRequest.post("https://partner.example/prices")
            .payload(Fluxzero.downcast(event, 0))
            .build());
}
```

## Input in the old shape

A web request has no revision, so an upcaster does not see its body. Give the old endpoint a record with the old
fields, and make the current command from it:

```java
public record AddProductRevision0(ProductId productId, String name, BigDecimal price) {
}

@HandlePost("/v1/products")
void add(AddProductRevision0 body) {
    Fluxzero.sendCommandAndWait(
            new AddProduct(body.productId(), body.name(), new Money("EUR", body.price())));
}
```

## Testing

```java
final TestFixture fixture = TestFixture.create(new ProductEndpoint(), new ProductViewDowncaster());

@Test
void theOldApiStillGivesANumber() {
    fixture.givenCommands("/catalog/add-product.json")
            .whenGet("/v1/products/p1")
            .expectResult(JsonUtils.fromFile("/catalog/product-view-revision-0.json", JsonNode.class));
}
```

The file has no `@class`, because the result is plain JSON. That is why it is read with `JsonUtils` here.

## Edge cases

- **No downcaster for a revision.** There is no error: the value stays in the shape it has at that point. Test each
  old endpoint.
- **A value with `@FilterContent`.** Filter first, then downcast. The result of `downcast` is JSON, and
  `filterContent` leaves JSON as it is, so a hidden field would be sent. This also counts for `@FilterContent` on
  the endpoint:
  `Fluxzero.downcast(Fluxzero.filterContent(product, user), 0)`.
- **Something that the old shape cannot say**, such as a price in dollars where the client expects euros. Decide what
  the client gets and test it; a downcaster can also leave the field out.

## Do not

| Do not | Instead |
| --- | --- |
| Downcast before storing or publishing | Store the current shape; upcasters read the old data |
| Downcast for a handler in the application | Let it use the current class |
| Return the current class from an old endpoint because "nothing breaks yet" | Downcast to the revision of the client |
| Keep old endpoints forever | Remove the endpoint, then the downcaster |

## More

`/docs/sdk/guides/upcast-stored-data` is the way for old data that comes in from the store, and
`/docs/sdk/manuals/web` describes endpoints.
