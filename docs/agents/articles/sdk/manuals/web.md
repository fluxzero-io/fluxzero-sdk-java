# Web endpoints

`io.fluxzero.sdk.web.HandleGet`, `io.fluxzero.sdk.web.HandlePost`, `io.fluxzero.sdk.web.Path`

## Purpose

A web endpoint makes the application reachable over HTTP. It is a handler like the others: a class with methods
that Fluxzero calls for a request.

HTTP is only one way in. The commands and queries are the application itself; an endpoint takes what is in the
request, sends a command or a query, and returns the result. The rules and the authorization of the data stay in
the command or query, so they hold for every way in.

The application is never open to the internet itself. A request arrives at Fluxzero, which logs it as a message;
the application reads it from there, like a command or an event, and its response goes back the same way. More
than one application can read the same requests.

## An endpoint

```java
@Component
@Path("/api/orders")
public class OrderEndpoint {
    @HandlePost
    OrderId place(OrderDetails details) {
        OrderId orderId = Fluxzero.generateId(OrderId.class);
        Fluxzero.sendCommandAndWait(new PlaceOrder(orderId, details));
        return orderId;
    }

    @HandleGet("/{orderId}")
    Order get(@PathParam OrderId orderId) {
        return Fluxzero.queryAndWait(new GetOrder(orderId));
    }

    @HandleGet
    List<Order> find(@QueryParam String term, @QueryParam OrderStatus status, @QueryParam Integer page) {
        return Fluxzero.queryAndWait(new FindOrders(term, status, page));
    }

    @HandlePost("/{orderId}/cancel")
    void cancel(@PathParam OrderId orderId) {
        Fluxzero.sendCommandAndWait(new CancelOrder(orderId));
    }
}
```

| Part | What it does |
| --- | --- |
| `@Path` on the class | The start of the path of every method. A value that starts with `/` is the whole path; one without it comes after the `@Path` of the package |
| `@HandleGet`, `@HandlePost`, `@HandlePut`, `@HandlePatch`, `@HandleDelete` | The method and the rest of the path |
| A parameter without annotation | The body, read from JSON into that type |
| `@PathParam`, `@QueryParam` | A value from the path or the query string, converted to the type of the parameter, also an ID or an enum |
| The return value | The body of the response, as JSON |

The sender of the request is the sender of the command or query that the endpoint sends, so a `Sender` or `UserId`
parameter in `@Apply` or a rule gets the user of the request.

## What the caller gets

| What happens | Status |
| --- | --- |
| The method returns a value | 200 |
| The method returns nothing | 204 |
| The payload or a parameter is not valid (`ValidationException`) | 400 |
| A user is needed and there is none (`UnauthenticatedException`) | 401 |
| The sender may not (`UnauthorizedException`) | 403 |
| The Model is not found (`NotFoundException`) | 404 |
| A rule refuses (`IllegalCommandException`) | 403 |
| Anything else goes wrong | 500 |

An endpoint does not catch these errors or translate them. The message of a functional error goes to the caller.
A technical error gives only `An unexpected error occurred.`, so nothing of the inside leaks out.

## More possibilities

| Need | Use |
| --- | --- |
| A Model with its children as JSON | Return its `Graph<T>`; see `/docs/sdk/manuals/graph` |
| Another status, headers or content type | Return a `WebResponse`: `WebResponse.builder().status(201).header("Location", url).payload(body).build()` |
| A header, a cookie, a form field | `@HeaderParam`, `@CookieParam`, `@FormParam` on a parameter |
| One field of a JSON body | `@BodyParam` on a parameter with the name of the field; `null` when the field is missing |
| An endpoint without a user, such as a health check | `@NoUserRequired` on the method |
| An open connection to the browser | `@SocketEndpoint`; see `/docs/sdk/manuals/websocket` |
| A parameter that must be there or have a form | A constraint on it: `@QueryParam @NotBlank String term` |

## In a test

```java
TestFixture.create(new OrderEndpoint())
        .whenPostByUser(customer, "/api/orders", "/ordering/order-details.json")
        .expectEvents(PlaceOrder.class);

fixture.givenCommandsByUser(customer, "/ordering/place-order.json")
        .whenGet("/api/orders/o1")
        .expectResult(Order.class);
```

The file holds the body as a caller sends it, so without `@class`. There is `whenGet`, `whenPost`, `whenPut`,
`whenPatch` and `whenDelete`, each with a `ByUser` form, and
`expectWebResponse(response -> response.getStatus() == 403)` for the status. The rules themselves are tested on the
command; an endpoint test shows that the request arrives as the right command or query.

When the endpoint makes the ID itself, a next step can use it in its path:

```java
fixture.whenPostByUser(customer, "/api/orders", "/ordering/order-details.json")
        .andThen()
        .whenGet("/api/orders/{orderId}")
        .expectResult(Order.class);
```

`{orderId}` is filled with the result of the step before it. This works in a path only, not in a JSON file.

## Edge cases

- **A query parameter that is not sent.** The parameter is `null`, so an optional number is an `Integer`. An
  `int` is required: without it the caller gets a 400 with `The query parameter 'page' is required.` A value that
  cannot be read, such as an unknown enum value, gives a 400 that names the parameter too.
- **Who may call an endpoint.** A requirement on the package of the endpoint class, such as `@RequiresUser`, holds
  for every method in it; an annotation on the method wins. This is on top of what the command or query itself
  requires; see `/docs/sdk/manuals/authorization`.
- **The ID of a new Model.** The endpoint generates it and returns it, so the caller knows the ID without a second
  request.

## Do not

| Do not | Use instead |
| --- | --- |
| Check rules or ownership in the endpoint | `@AssertLegal` on the command. Constraints on the parameters, such as `@NotNull`, are fine |
| Load a Model or search in the endpoint | Send a query |
| Change a Model in the endpoint | Send a command |
| Catch errors to make a response | Let the error through; it gets its status by itself |
| Take the user from a header or the body | A `Sender` parameter where it is needed |
| Make a separate request and response type that repeats the command | The details value as the body, and the Model or a view as the result |
| `Fluxzero.sendAndForgetCommand` for a request that should report a refusal | `Fluxzero.sendCommandAndWait` |

## Types

```java
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.web.HandleGet;
import io.fluxzero.sdk.web.HandlePost;
import io.fluxzero.sdk.web.Path;
import io.fluxzero.sdk.web.PathParam;
import io.fluxzero.sdk.web.QueryParam;
import io.fluxzero.sdk.web.WebResponse;
import org.springframework.stereotype.Component;
```

## More

Routing and the other parameter annotations are in `/docs/sdk/web/routing-and-binding`, API documentation in
`/docs/sdk/manuals/api-doc`, static files in `/docs/sdk/manuals/serve-static`, transport in
`/docs/sdk/web/advanced-transport`, and testing in `/docs/sdk/testing/http`. Calling the HTTP API of another party
is in `/docs/sdk/manuals/web-requests`. An endpoint that another system calls is in
`/docs/sdk/guides/receive-webhooks`.
