# Test data in JSON files

`io.fluxzero.sdk.test.TestFixture`

## Purpose

A test gives messages and expects messages. Written as JSON files, they show what a caller really sends and
gets, they can be read without the Java classes, and the same file serves as input in one test and as expected
output in another. A change of a class that breaks the shape of its JSON then fails a test.

## A file for what is given and expected

`src/test/resources/catalog/add-product.json`:

```json
{
  "@class": "AddProduct",
  "productId": "p1",
  "details": {
    "name": "Desk lamp"
  }
}
```

```java
TestFixture.create()
        .whenCommand("/catalog/add-product.json")
        .expectEvents("/catalog/add-product.json");
```

A text that starts with `/` and ends with `.json` is read as a file from the test resources. `@class` says which
type it is: the short name of the class in an application that registers its types, as the starter application
does, and otherwise the full name.

| A file can be | Example |
| --- | --- |
| A command, event or other message that is given | `givenCommands("/catalog/add-product.json")` |
| The message of the `when` | `whenCommand("/catalog/add-product.json")` |
| What is expected | `expectEvents(...)`, `expectCommands(...)`, `expectResult("/catalog/product.json")` |
| The body of a web request | `whenPost("/products/p1", "/catalog/product-body.json")` |

A small query, such as one ID, may use its constructor: `whenQuery(new GetProduct(productId))` reads better.

## A file that differs in a few fields

```json
{
  "@extends": "/catalog/add-product.json",
  "details": {
    "name": ""
  }
}
```

`@extends` takes everything from the other file and replaces only the fields that are written here. Keep one
complete, valid file per message and let each variant change one thing, so the test shows which field makes the
difference.

## Options

- **Several messages in one file.** A JSON array, given with `givenCommands("/catalog/two-products.json")`. The
  commands run in the order of the file.
- **A path next to the file.** `"@extends": "add-product.json"` without `/` is found in the folder of the file
  that names it.
- **Data in an older shape.** `@revision` next to `@class` sends the file through the upcasters; see
  `/docs/sdk/manuals/versioning`.

## Edge cases

- **Two types with the same short name.** Add the last part of the package: `ordering.api.PlaceOrder`. An application
  that does not register its types with `@RegisterType` needs the full class name.
- **A body of a web request has no `@class`.** It is what a caller sends, and the endpoint decides the type.
- **A file that is not found** fails the test with `File not found` and the path.
- **A file of the wrong type as expectation** fails with a message that the result has an unexpected type.
- **A file that extends a file that extends a file** works. What is sent is then spread over three files, so
  keep a chain short.

## Do not

| Do not | Use instead |
| --- | --- |
| Build commands, events or expected results with constructors in a test | A JSON file |
| Copy a whole file to change one field | `@extends` |
| Write the JSON as a text in the test | A file |
| Put test files next to the classes or in `src/main` | `src/test/resources`, in a folder per domain |
| Compare a result field by field in Java | `expectResult` with a file |

## Types

```java
import io.fluxzero.sdk.test.TestFixture;
```

## More

`/docs/sdk/testing/json-fixtures` describes the files in depth and `/docs/sdk/manuals/test-fixture` the fixture
itself. The short names of types are in `/docs/sdk/serialization/registered-type-names`.
