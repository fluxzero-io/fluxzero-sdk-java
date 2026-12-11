# Keep a browser up to date over a WebSocket

`io.fluxzero.sdk.web.SocketEndpoint`

## Purpose

A page that must show a change at once, without asking again, keeps a connection open: a WebSocket. A
`@SocketEndpoint` is the handler for such connections. Fluxzero makes one instance per open connection, lets it
handle the messages of the browser, and lets it handle events like any other handler, so it can pass them on.

## An endpoint that passes events on

```java
@SocketEndpoint
@Path("/products/live")
public record ProductFeed(SocketSession session) {
    @HandleSocketOpen
    static ProductFeed open(SocketSession session) {
        session.sendMessage(Fluxzero.queryAndWait(new FindProducts()));
        return new ProductFeed(session);
    }

    @HandleEvent
    void handle(ProductAdded event) {
        session.sendMessage(event);
    }
}
```

The static method runs when a browser connects. It sends the current state and returns the instance for this
connection, which holds the `SocketSession`. From then on every `ProductAdded` reaches the instance of every open
connection, and each sends it to its own browser. Fluxzero throws the instance away when the connection closes.

| Need | Use |
| --- | --- |
| Do something when a browser connects | `@HandleSocketOpen` on a static method that returns the instance |
| Send to the browser | `session.sendMessage(value)`; the value is sent as JSON |
| Handle a message of the browser | `@HandleSocketMessage`; what the method returns is sent back |
| React to an event, a result or another message | The usual handler annotation on a method of the endpoint |
| Do something when the connection closes | `@HandleSocketClose` |

## Only the connections that it concerns

```java
@SocketEndpoint
@Path("/orders/{orderId}/live")
public record OrderFeed(SocketSession session, @Association OrderId orderId) {
    @HandleSocketOpen
    static OrderFeed open(SocketSession session, @PathParam OrderId orderId) {
        return new OrderFeed(session, orderId);
    }

    @HandleEvent
    void handle(ShipOrder event) {
        session.sendMessage(event);
    }
}
```

A field with `@Association` works as in a stateful handler: an event reaches only the connections whose field
has the value that the event carries. See `/docs/sdk/manuals/stateful`.

## In a test

```java
WebRequest open = WebRequest.builder().method(HttpRequestMethod.WS_OPEN).url("/products/live")
        .metadata(Metadata.of("sessionId", "s1")).build();

TestFixture.create(new Announcer()).registerHandlers(ProductFeed.class)
        .givenWebRequest(open)
        .whenCommand("/catalog/add-product.json")
        .expectWebResponse(response -> response.getPayload() instanceof ProductAdded);
```

A connection is a web request with the method `WS_OPEN` and a session ID in its metadata; a message of the
browser has the method `WS_MESSAGE` and the same session ID. What the endpoint sends is a web response. The
endpoint is registered by its class, because Fluxzero makes the instances.

## Edge cases

- **Every instance of the application.** An event is handled by one instance of the application, and that
  instance only has its own connections. Use `@HandleNotification` instead of `@HandleEvent` when the application
  runs more than once: a notification reaches every instance.
- **One session in a shared field.** An endpoint that is one object with one `SocketSession` field only serves
  the browser that connected last. Return an instance per connection from `@HandleSocketOpen`.
- **A message for a connection that is not open** is not handled.
- **The state at the start.** Send it in `@HandleSocketOpen`. A browser that connects later has missed the
  earlier events.
- **Who may connect.** `@RequiresUser` and `@RequiresRole` work as on other endpoints; see
  `/docs/sdk/manuals/authorization`.

## Do not

| Do not | Use instead |
| --- | --- |
| Keep a list or map of sessions yourself | An instance per connection; Fluxzero keeps them |
| Let the browser ask again every few seconds | A `@SocketEndpoint` that sends on an event |
| Send a change from the command handler or from `@Apply` | A handler of the event in the endpoint |
| Filter in the method for which connection an event is | `@Association` on a field |
| Start a server and a browser to test the endpoint | `TestFixture` with `WS_OPEN` and `WS_MESSAGE` requests |

## Types

```java
import io.fluxzero.common.api.Metadata;
import io.fluxzero.sdk.tracking.handling.Association;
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
depth is in `/docs/sdk/testing/websocket`, and notifications in `/docs/sdk/handlers/specialized`.
