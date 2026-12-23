# Web endpoints in depth

`io.fluxzero.sdk.web.Path`, `io.fluxzero.sdk.web.WebFormPart`, `io.fluxzero.sdk.web.BodyBinding`

## Purpose

This article has the less common forms of a web endpoint. Start with `/docs/sdk/manuals/web`.

| Need | Use |
| --- | --- |
| One prefix for all endpoints of a package | `@Path` in `package-info.java` |
| A path that matches only numbers, or everything below it | `/{id:[0-9]+}`, `/files/*` |
| Receive a file | `@FormParam WebFormPart file` |
| Let the caller download a file | A `WebResponse` with a content type and a `Content-Disposition` header |
| Refuse JSON with unknown fields, or with a field that occurs twice | `bodyBinding = BodyBinding.EXACT` or `STRICT` |
| Refuse a body that is too large | `maxBodyBytes` |

## Paths

The paths of the package, the class and the method come one after the other:

```java
@Path("/api")
package com.example.shop;

import io.fluxzero.sdk.web.Path;
```

```java
@Path("orders")
public class OrderEndpoint {
    @HandleGet("/latest")
    Order latest() {
        return Fluxzero.queryAndWait(new GetLatestOrder());
    }
}
```

This endpoint is at `/api/orders/latest`. A `@Path` that starts with `/` drops everything before it:

| On the class | Path |
| --- | --- |
| `@Path("orders")` | `/api/orders/latest` |
| `@Path("/orders")` | `/orders/latest` |

The `/` at the start of a value in `@HandleGet` has no such effect; `"/latest"` and `"latest"` are the same.

| Path in `@HandleGet` | Matches |
| --- | --- |
| `/latest` next to `/{orderId}` | The fixed path wins, whatever the order of the methods |
| `/{number:[0-9]+}` | Only a value of that form |
| `/files/*` | Everything below `/files` |
| `{"/current", "/latest"}` | Both paths |

## Other places to read from

| Need | Parameter |
| --- | --- |
| A header with another name than the parameter | `@HeaderParam("X-Tenant") String tenant` |
| A cookie | `@CookieParam String theme` |
| A query parameter that occurs more than once | `@QueryParam List<OrderStatus> status`; `null` when it is not sent |
| One field of a JSON body | `@BodyParam String name`; `null` when the field is missing |
| A field of a form | `@FormParam String label` |

## Receive a file

```java
@HandlePost("/{orderId}/photos")
void upload(@PathParam OrderId orderId, @FormParam String label, @FormParam WebFormPart file) {
    Fluxzero.sendCommandAndWait(new AddPhoto(orderId, label, file.getFileName(), file.getContent()));
}
```

The caller sends a form with `multipart/form-data`. `WebFormPart` also has `getContentType()` and
`getInputStream()`. The bytes in a command stay in the message log. For large files or files that must be deleted
later, store the file elsewhere and put only its location in the command.

## Let the caller download a file

```java
@HandleGet("/export.csv")
WebResponse export() {
    String csv = Fluxzero.queryAndWait(new ExportOrders());
    return WebResponse.builder()
            .contentType("text/csv")
            .header("Content-Disposition", "attachment; filename=\"orders.csv\"")
            .payload(csv)
            .build();
}
```

Without a `WebResponse`, a `String` is sent as `text/plain`, a `byte[]` as `application/octet-stream`, and any
other object as JSON.

## A stricter body

By default an unknown field is ignored, `"2"` is accepted for a number, and the last value counts when a field occurs
twice.

```java
@HandlePost(bodyBinding = BodyBinding.EXACT, maxBodyBytes = 10_000)
OrderId place(OrderDetails details) {
    OrderId orderId = Fluxzero.generateId(OrderId.class);
    Fluxzero.sendCommandAndWait(new PlaceOrder(orderId, details));
    return orderId;
}
```

| Body | Default | `STRICT` | `EXACT` |
| --- | --- | --- | --- |
| A field that occurs twice, or text after the JSON | Accepted | 400 | 400 |
| An unknown field, or text where a number belongs | Accepted | Accepted | 400 |
| No body at all | The parameter is `null` | 400 | 400 |
| JSON that cannot be read | 400 | 400 | 400 |

A body above `maxBodyBytes` gives a 413. Use `EXACT` for a caller that must notice its own mistakes, such as another
system. For the application's own screens the default is enough.

## Edge cases

- **An empty body.** With the default, the parameter is `null` and the method is called. Put `@NotNull` on the
  parameter to give the caller a 400.
- **A value in the path.** It is decoded once: `/a%2Fb` gives `a/b`, and a `+` stays a `+`.
- **`HEAD` and `OPTIONS`.** Every `@HandleGet` also answers these; no method is needed.
- **A result that comes later.** Return a `CompletableFuture`; the caller waits for its value.

## Do not

| Do not | Instead |
| --- | --- |
| Repeat `/api` in every endpoint class | `@Path("/api")` on the package, and a class path without `/` at the start |
| Read an uploaded file from JSON as Base64 | A form with `WebFormPart` |
| Write a check for unknown fields or size in the method | `BodyBinding.EXACT` and `maxBodyBytes` |

## More

The Javadoc of `HandleWeb` and `BodyBinding` has the exact contract. Static files are in
`/docs/sdk/manuals/serve-static`, and a call from another system with a signature is in
`/docs/sdk/guides/receive-webhooks`.
