# Keep a browser up to date over a WebSocket

`io.fluxzero.sdk.web.SocketEndpoint`

## Purpose

A page that must show a change at once, without asking again, keeps a connection open: a WebSocket. A
`@SocketEndpoint` is the handler for such connections. Fluxzero makes one instance per open connection, lets it
handle the messages of the browser, and lets it handle other messages like any handler, so it can pass changes on.

## An endpoint that passes every change on

```java
@SocketEndpoint
@Path("/products/live")
public record ProductFeed(SocketSession session) {
    @HandleSocketOpen
    static ProductFeed open(SocketSession session) {
        return new ProductFeed(session);
    }

    @HandleNotification
    void handle(Graph<Product> product) {
        session.sendMessage(product.get());
    }
}
```

The static method runs when a browser connects and returns the instance for this connection, which holds the
`SocketSession`. A handler method whose only payload parameter is a `Graph<Product>` is called for every change
of a `Product`, whatever the command was, and each instance sends the new state to its own browser. Fluxzero
throws the instance away when the connection closes. In a Spring application the class is found by itself, like
a `@Stateful` handler.

`@HandleNotification` handles events like `@HandleEvent`, but in every running instance of the application. An
endpoint needs that: a connection lives in one instance, and with `@HandleEvent` only one instance gets the event.

| Need | Use |
| --- | --- |
| Do something when a browser connects | `@HandleSocketOpen` on a static method that returns the instance |
| Send to the browser | `session.sendMessage(value)`; the value is sent as JSON |
| Follow every change of a Model | `@HandleNotification` with a `Graph<T>` as only payload parameter |
| React to one kind of event | `@HandleNotification` with the event as parameter |
| Handle a message of the browser | `@HandleSocketMessage`; what the method returns is sent back |
| Do something when the connection closes | `@HandleSocketClose` |

## Only the connections that it concerns

```java
@SocketEndpoint
@Path("/products/{productId}/live")
public record OneProductFeed(SocketSession session, @Association ProductId productId) {
    @HandleSocketOpen
    static OneProductFeed open(SocketSession session, @PathParam ProductId productId) {
        session.sendMessage(Fluxzero.queryAndWait(new GetProduct(productId)));
        return new OneProductFeed(session, productId);
    }

    @HandleNotification
    void handle(Graph<Product> product) {
        session.sendMessage(product.get());
    }
}
```

A field with `@Association` works as in a stateful handler: a change reaches only the connections whose field
has the ID of the Model that changed. The page gets the current state when it connects and every later state
after that. See `/docs/sdk/manuals/stateful`.

## In a test

```java
WebRequest open = WebRequest.builder().method(HttpRequestMethod.WS_OPEN).url("/products/live")
        .metadata(Metadata.of("sessionId", "s1")).build();

TestFixture.create().registerHandlers(ProductFeed.class)
        .givenWebRequest(open)
        .whenCommand("/catalog/add-product.json")
        .expectWebResponse(response -> response.getPayload() instanceof Product);
```

A connection is a web request with the method `WS_OPEN` and a session ID in its metadata; a message of the
browser has the method `WS_MESSAGE` and the same session ID. What the endpoint sends is a web response. The
endpoint is registered by its class, because Fluxzero makes the instances.

## Edge cases

- **One session in a shared field.** An endpoint that is one object with one `SocketSession` field only serves
  the browser that connected last. Return an instance per connection from `@HandleSocketOpen`.
- **A message for a connection that is not open** is not handled.
- **The state at the start.** Send it in `@HandleSocketOpen`. A browser that connects later has missed the
  earlier changes, and a notification is not replayed.
- **Who may connect.** `@RequiresUser` and `@RequiresRole` work as on other endpoints; see
  `/docs/sdk/manuals/authorization`.

## Do not

| Do not | Use instead |
| --- | --- |
| Keep a list or map of sessions yourself | An instance per connection; Fluxzero keeps them |
| Let the browser ask again every few seconds | A `@SocketEndpoint` that sends on a change |
| Use `@HandleEvent` in an endpoint | `@HandleNotification`, so every instance of the application gets it |
| Send a change from the command handler or from `@Apply` | A notification handler in the endpoint |
| Filter in the method for which connection a change is | `@Association` on a field |
| Start a server and a browser to test the endpoint | `TestFixture` with `WS_OPEN` and `WS_MESSAGE` requests |

## Types

```java
import io.fluxzero.common.api.Metadata;
import io.fluxzero.sdk.modeling.Graph;
import io.fluxzero.sdk.tracking.handling.Association;
import io.fluxzero.sdk.tracking.handling.HandleNotification;
import io.fluxzero.sdk.web.HandleSocketClose;
import io.fluxzero.sdk.web.HandleSocketMessage;
import io.fluxzero.sdk.web.HandleSocketOpen;
import io.fluxzero.sdk.web.HttpRequestMethod;
import io.fluxzero.sdk.web.Path;
import io.fluxzero.sdk.web.SocketEndpoint;
import io.fluxzero.sdk.web.SocketSession;
import io.fluxzero.sdk.web.WebRequest;
```

## More

Requests from the server to the browser, pings and closing are in the Javadoc of `SocketSession`. Testing in
depth is in `/docs/sdk/testing/websocket`, notifications in `/docs/sdk/handlers/specialized` and `Graph<T>` in
`/docs/sdk/manuals/graph`.
