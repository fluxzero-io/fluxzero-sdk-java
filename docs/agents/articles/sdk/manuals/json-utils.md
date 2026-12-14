# Convert objects to and from JSON

`io.fluxzero.common.serialization.JsonUtils`

## Purpose

Fluxzero converts payloads, Models, results and request bodies to and from JSON by itself. Code that has to do it
by hand, such as reading the answer of another system or writing a value to a log line, uses `JsonUtils`. It reads
and writes JSON in the same way as Fluxzero does, so dates, typed IDs and `Decimal` values come out the same
everywhere. It replaces an `ObjectMapper` of your own.

## Read and write

```java
String json = JsonUtils.asJson(shipment);
Shipment shipment = JsonUtils.fromJson(json, Shipment.class);
```

```java
public record Shipment(String id, Instant sentAt, List<String> items, Price price, String note) {
}
```

A shipment is written as
`{"id":"s1","sentAt":"2026-12-13T10:15:30Z","items":["lamp"],"price":{"amount":"12.50","currency":"EUR"}}`: a time
is text in ISO form, and a value that is `null`, here the note, is left out.

| Need | Use |
| --- | --- |
| An object as JSON text | `JsonUtils.asJson(object)`; `asPrettyJson(object)` with line breaks |
| JSON text as an object | `JsonUtils.fromJson(json, Shipment.class)` |
| JSON text as a list | `JsonUtils.fromJson(json, tf -> tf.constructCollectionType(List.class, Price.class))` |
| An object as another type, such as a map as a record | `JsonUtils.convertValue(map, Price.class)` |
| Read a value without a class for it | `JsonUtils.readTree(json).at("/price/currency").asText()` |
| Build JSON without a class for it | `JsonUtils.newObjectNode("orderId", id, "items", items)` |
| An object as a tree | `JsonUtils.valueToTree(object)` |
| An object with some values replaced | `JsonUtils.merge(shipment, new ShipmentPatch("fragile", null))` |
| An object from a JSON file on the classpath | `JsonUtils.fromFile("/data/price.json", Price.class)` |

`merge` gives a new object of the type of the first argument. Every value of the second that is not `null`
replaces the value of the first; a `null` leaves it as it was.

## JSON files

`JsonUtils.fromFile` reads a resource by its absolute path. With a class as second argument the file needs nothing
extra. Without one, the file names its class in `@class`, as the JSON files of a test do:

```json
{
  "@class": "com.example.shop.releases.ReleaseNote",
  "noteId": "build-1",
  "text": "First build"
}
```

A file can take over another with `"@extends": "note.json"` and give only what differs. A test does not call
`fromFile`: it passes the path to the fixture; see `/docs/sdk/manuals/test-json`.

## Edge cases

- **An unknown property is skipped.** JSON with a property that the class does not have is read without an error.
- **A list, set or map is never `null`.** A property that is absent from the JSON, or `null` in it, is `null` in
  the object. A list, a set and a map are empty instead, by design, so code that reads them needs no `null` check.
  An array stays `null`.
- **No type, no object.** `fromJson(json)` and `fromFile(path)` without a class need `@class` in the JSON; without
  it they throw an `InvalidTypeIdException`.
- **`merge` replaces a nested value whole.** A patch with only the currency of the price gives a price with that
  currency and no amount.
- **A missing file.** `fromFile` throws `IllegalArgumentException: File not found: /data/missing.json`.

## Do not

| Do not | Use instead |
| --- | --- |
| `new ObjectMapper()` or a mapper of your own | `JsonUtils` |
| Convert a payload, a result or a request body by hand | Nothing; declare the type as the parameter or return type |
| Build JSON by joining text | `JsonUtils.asJson(object)`, or `newObjectNode(...)` |
| Copy an object field by field to change one value | A `with` method on the record, or `JsonUtils.merge` for a patch |
| Read a test file with `fromFile` in a test | The path as argument of the fixture method |
| Change `JsonUtils.writer` or `JsonUtils.reader` | Annotations on the class, such as `@JsonProperty` |
| Check a list or map from JSON for `null` | Nothing; it is empty when it was not given |

## Types

```java
import io.fluxzero.common.serialization.JsonUtils;
```

## More

The other overloads are in the Javadoc of `io.fluxzero.common.serialization.JsonUtils`. Short class names in
`@class` are in `/docs/sdk/manuals/test-fixture`.
