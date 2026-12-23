# Document endpoints with OpenAPI

`io.fluxzero.sdk.web.ApiDoc`, `io.fluxzero.sdk.web.ApiDocInfo`

## Purpose

A frontend or another team needs to know which endpoints there are and what they take and return. `@ApiDoc` adds
endpoints to an OpenAPI document that Fluxzero generates from the endpoints themselves, and `@ApiDocInfo` serves
that document and a page to read it. There is no second description to keep up to date.

## Document the endpoints of a package

```java
@Path("/api")
@ApiDoc
@ApiDocInfo(title = "Shop API", version = "1.0.0", serveOpenApi = true, serveApiReference = true)
package com.example.shop.catalog;

import io.fluxzero.sdk.web.ApiDoc;
import io.fluxzero.sdk.web.ApiDocInfo;
import io.fluxzero.sdk.web.Path;
```

```java
@Component
public class ProductEndpoint {
    @ApiDoc(summary = "Get a product", operationId = "getProduct")
    @HandleGet("/products/{productId}")
    ProductDetails get(@PathParam ProductId productId) {
        return Fluxzero.queryAndWait(new GetProduct(productId));
    }
}
```

`/api/openapi.json` gives the document and `/api/docs` the page. The document holds every endpoint of the package
with its path, its parameters and the shape of its request and response. `summary` and `operationId` add a
description and a stable name for generated clients. Endpoints outside an `@ApiDoc` package, class or method are
not in it. The document is also written to `META-INF/fluxzero/openapi.json` when the code is compiled.

| Need | Use |
| --- | --- |
| Document one class or one method | `@ApiDoc` on that class or method instead of the package |
| A required field | A Jakarta constraint such as `@NotBlank`, or `@ApiDoc(required = true)` on the field |
| Leave an endpoint out | `@ApiDoc(exclude = true)` on the method |
| A Model with its children as response | `@ApiDocResponse(status = 200, modelGraph = Order.class)`; see `/docs/sdk/manuals/graph` |

## Edge cases

- **The document is open to everyone.** `/api/openapi.json` and `/api/docs` work without a user, also when the
  endpoints need one. Serve them only when that is intended.
- **One document.** The document holds the documented endpoints of the whole application, wherever it is served.
- **Security is not documented.** `@RequiresUser` does not show in the document; check the generated document
  before relying on it.

## Do not

| Do not | Use instead |
| --- | --- |
| Write or keep an OpenAPI file by hand | `@ApiDoc`; the document follows the endpoints |
| Add `@ApiDoc` on every method of a documented package | `@ApiDoc` on the package; on a method only for a summary or name |
| Serve the document where it must stay private | `serveOpenApi = false`; use the generated file instead |

## Types

```java
import io.fluxzero.sdk.web.ApiDoc;
import io.fluxzero.sdk.web.ApiDocInfo;
import io.fluxzero.sdk.web.ApiDocResponse;
import io.fluxzero.sdk.web.HandleGet;
import io.fluxzero.sdk.web.Path;
import io.fluxzero.sdk.web.PathParam;
import jakarta.validation.constraints.NotBlank;
import org.springframework.stereotype.Component;
```

## More

Endpoints are in `/docs/sdk/manuals/web`. Servers, security schemes, merged documents from several modules and
other options are in `/docs/sdk/web/api-discovery` and `/docs/sdk/web/api-discovery-options`.
