# Convert objects to and from JSON

`io.fluxzero.common.serialization.JsonUtils`

## Purpose

Fluxzero converts payloads, Models, results and request bodies to and from JSON by itself. Code that has to do it
by hand, such as reading the answer of another system, uses `JsonUtils`. It reads and writes JSON in the same way
as Fluxzero does, so dates, typed IDs and `Decimal` values come out the same everywhere. It replaces an
`ObjectMapper` of your own.

## Read and write

```java
String json = JsonUtils.asJson(shipment);
Shipment shipment = JsonUtils.fromJson(json, Shipment.class);
```

| Need | Use |
| --- | --- |
| An object as JSON text | `JsonUtils.asJson(object)`; `asPrettyJson(object)` with line breaks |
| JSON text as an object | `JsonUtils.fromJson(json, Shipment.class)` |
| An object as another type, such as a map as a record | `JsonUtils.convertValue(map, Price.class)` |
| Read a value without a class for it | `JsonUtils.readTree(json).at("/price/currency").asText()` |
| Build JSON without a class for it | `JsonUtils.newObjectNode("orderId", id, "items", items)` |
| An object with some values replaced | `JsonUtils.merge(shipment, patch)`: every value of the patch that is not `null` replaces that of the shipment |
| An object from a JSON file on the classpath | `JsonUtils.fromFile("/data/price.json", Price.class)` |

A path that starts with `/` is read from the root of the classpath. Any other path, such as `"price.json"`, is
read from the package of the class that makes the call.

## Edge cases

- **A value that is `null` is left out** when an object is written.
- **An unknown property is skipped** when JSON is read.
- **A list, set or map is never `null`.** When the JSON does not give it, it is empty, so code that reads it needs
  no `null` check.
- **Without a class the JSON names its type.** `fromJson(json)` and `fromFile(path)` need `@class` in the JSON, as
  the JSON files of a test have; see `/docs/sdk/manuals/test-json`.
- **`merge` replaces a nested value whole.** A patch with only the currency of a price gives a price without an
  amount.

## Do not

| Do not | Use instead |
| --- | --- |
| `new ObjectMapper()` or a mapper of your own | `JsonUtils` |
| Convert a payload, a result or a request body by hand | Nothing; declare the type as the parameter or return type |
| Build JSON by joining text | `JsonUtils.asJson(object)`, or `newObjectNode(...)` |
| Read a test file with `fromFile` in a test | The path as argument of the fixture method |
| Check a list or map from JSON for `null` | Nothing; it is empty when it was not given |

## Types

```java
import io.fluxzero.common.serialization.JsonUtils;
```

## More

The other methods are in the Javadoc of `io.fluxzero.common.serialization.JsonUtils`.
