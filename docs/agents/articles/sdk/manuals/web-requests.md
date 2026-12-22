# Call another HTTP service

`io.fluxzero.sdk.web.WebRequest`

## Purpose

An application calls the HTTP API of another party to do something there or to read something there. In Fluxzero
such a call is a message too: the request and the response go through Fluxzero and are logged, so they can be
traced and a test can stand in for the other party. Each call gets its own command or query, so the rest of the
application does not know that HTTP is involved.

## A call as a query or a command

```java
public record GetPartnerOrder(@NotBlank String orderId) implements Request<PartnerOrder> {
    @HandleQuery
    PartnerOrder handle() {
        WebResponse response = Fluxzero.sendWebRequestAndWait(
                WebRequest.get("https://partner.example/api/orders/" + orderId)
                        .header("Authorization", "Bearer " + ApplicationProperties.requireProperty("partner.token"))
                        .build());
        if (response.getStatus() != 200) {
            throw new IllegalStateException("Partner answered " + response.getStatus());
        }
        return response.getPayloadAs(PartnerOrder.class);
    }
}
```

Reading at the other party is a query; doing something there is a command, with `WebRequest.post(url).body(value)`.
The payload carries what the call needs and handles itself, so it runs in the instance that sends it. The rest of
the application uses it like any other: `Fluxzero.queryAndWait(new GetPartnerOrder(orderId))`.

| Part | What it does |
| --- | --- |
| `WebRequest.get`, `post`, `put`, `patch`, `delete` | Builds the request: URL, headers, body |
| `Fluxzero.sendWebRequestAndWait(request)` | Sends it and gives the `WebResponse` |
| `response.getStatus()` | The status; the call does not fail by itself on a 4xx or 5xx |
| `response.getPayloadAs(Type.class)` | The body, read from JSON |

## Where a call is made

| The call follows from | Make it in |
| --- | --- |
| A change of a Model | A handler of the event, which sends the command that makes the call; see `/docs/sdk/manuals/handlers` |
| A process with several steps | A stateful handler; see `/docs/sdk/manuals/stateful` |
| A rhythm, such as polling | A `@Periodic` schedule; see `/docs/sdk/manuals/scheduling` |
| A question of the user | The query that the endpoint sends |

## In a test

```java
public class PartnerStub {
    @HandleGet("https://partner.example/api/orders/{orderId}")
    PartnerOrder get(@PathParam String orderId) {
        return new PartnerOrder(orderId, "shipped");
    }
}

TestFixture.create(new PartnerStub())
        .whenQuery(new GetPartnerOrder("p1"))
        .expectResult("/partner/shipped-order.json")
        .expectWebRequest(request -> request.getPath().endsWith("/orders/p1"));
```

A handler class with the full URL stands in for the other party. Return a `WebResponse` with another status to
test a failure.

## Edge cases

- **A stub in the package of the endpoint.** In a test that goes through an endpoint, the endpoint waits for the
  request that the stub answers. Both are web handlers, and in one package they share a consumer, so the test
  fails with a deadlock or a timeout. Put the stub in another package, or give it a consumer of its own:
  `@Consumer(name = "partner-stub")` on the stub class.
- **No stub in a test.** The request waits for a response that never comes and fails with a timeout.
- **A failing call.** Throw when the status is not what was expected. The command or query then fails with a
  technical error, and an `@HandleError` method can react; see `/docs/sdk/manuals/errors`.
- **Secrets.** Read a token with `ApplicationProperties`, not from the payload: the payload is logged.

## Do not

| Do not | Use instead |
| --- | --- |
| Use another HTTP client | `Fluxzero.sendWebRequestAndWait` |
| Call the other party in `@Apply` or `@AssertLegal` | A handler that sends the command for the call; `@Apply` runs again when the Model is loaded |
| Call the other party from a web endpoint, a stateful handler or an event handler directly | A command or query for the call, sent from there |
| Make a service class with a method per call | A command or query per call |
| Put the call in a handler class | Inside the payload, so it runs where it is sent |
| Pass the response of the other party on as it is | Read it into a type of the application |

## Types

```java
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.configuration.ApplicationProperties;
import io.fluxzero.sdk.tracking.handling.HandleQuery;
import io.fluxzero.sdk.tracking.handling.Request;
import io.fluxzero.sdk.web.WebRequest;
import io.fluxzero.sdk.web.WebResponse;
```

## More

Retries, timeouts and the other settings of a request are in `/docs/sdk/web/outbound-requests`, and stubs in
`/docs/sdk/testing/http-stubs`.
